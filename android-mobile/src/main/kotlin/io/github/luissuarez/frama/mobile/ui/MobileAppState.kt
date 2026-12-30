package io.github.luissuarez.frama.mobile.ui

import android.content.Context
import android.os.SystemClock
import io.github.luissuarez.frama.domain.AppPreferences
import io.github.luissuarez.frama.domain.AppUpdateInfo
import io.github.luissuarez.frama.domain.BackendCapabilities
import io.github.luissuarez.frama.domain.CellularQualityTier
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.EndpointProbeResult
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.domain.FramaError
import io.github.luissuarez.frama.domain.HomeData
import io.github.luissuarez.frama.domain.ImportedServerHint
import io.github.luissuarez.frama.domain.ItemDetail
import io.github.luissuarez.frama.domain.LibraryQuery
import io.github.luissuarez.frama.domain.LocalSubtitleAttachment
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.MediaLibraryView
import io.github.luissuarez.frama.domain.MediaSourceSummary
import io.github.luissuarez.frama.domain.MobileConfigImportReport
import io.github.luissuarez.frama.domain.OfflineDownloadRecord
import io.github.luissuarez.frama.domain.PlaybackDiagnosticsSummary
import io.github.luissuarez.frama.domain.PlaybackFailureSampleInput
import io.github.luissuarez.frama.domain.PlaybackSelectionMemoryInput
import io.github.luissuarez.frama.domain.PlexDiscoveredServer
import io.github.luissuarez.frama.domain.PlexPinInfo
import io.github.luissuarez.frama.domain.RemoteSubtitleCandidate
import io.github.luissuarez.frama.domain.SeasonInfo
import io.github.luissuarez.frama.domain.ServerEndpoint
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerLoginRequest
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.SleepTimerPreset
import io.github.luissuarez.frama.domain.UserProfile
import io.github.luissuarez.frama.domain.VideoAspectMode
import io.github.luissuarez.frama.domain.WatchedRestoreSnapshot
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.domain.sortOfflineEpisodeRecords
import io.github.luissuarez.frama.mobile.platform.LocalSubtitleStore
import io.github.luissuarez.frama.mobile.platform.MobileNetworkHelper
import io.github.luissuarez.frama.mobile.platform.MobileOfflineDownloadManager
import io.github.luissuarez.frama.mobile.platform.MobilePlaybackServiceBridge
import io.github.luissuarez.frama.mobile.platform.MobilePreferencesStore
import io.github.luissuarez.frama.mobile.platform.MobileUserSettings
import io.github.luissuarez.frama.platform.AndroidDeviceCapabilityProbe
import io.github.luissuarez.frama.platform.AppUpdater
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.PlaybackSessionController
import io.github.luissuarez.frama.player.PlayerEngine
import io.github.luissuarez.frama.domain.RememberedTrackSelection
import io.github.luissuarez.frama.player.TransportState
import io.github.luissuarez.frama.player.shouldAutoPlayOnHotReload
import io.github.luissuarez.frama.state.ProfileSessionCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

enum class MobileTopTab(val label: String) {
    HOME("首页"),
    LIBRARY("片库"),
    SEARCH("搜索"),
    SETTINGS("设置"),
}

sealed interface MobileRoute {
    data class Tab(val tab: MobileTopTab) : MobileRoute
    data class Detail(val itemId: String) : MobileRoute
    data class Person(val personId: String, val personName: String) : MobileRoute
    data class Player(
        val itemId: String,
        val mediaSourceId: String? = null,
        val offlineRecordKey: String? = null,
    ) : MobileRoute
}

enum class MobileSheet {
    SERVER_SWITCHER,
    ADD_SERVER,
    OFFLINE_MANAGER,
    PUSH_TO_TV,
    CONFIG_TRANSFER,
    OTA_UPDATE,
    LICENSES,
    KIDS_LIBRARY_AUTH,
    PLAYER_EPISODES,
    PLAYER_TRACKS,
    PLAYER_SPEED_SLEEP,
    PLAYER_DIAGNOSTICS,
    PLAYER_OFFLINE,
}

enum class LibrarySortOption(val label: String, val sortBy: String, val defaultAscending: Boolean) {
    DATE_ADDED("最新入库", "DateCreated", false),
    RATING("评分", "CommunityRating", false),
    YEAR("年份", "ProductionYear", false),
    TITLE("名称", "SortName", true),
}

enum class ParentalGateAction {
    EXIT_KIDS_MODE,
    OPEN_SETTINGS,
    OPEN_ADD_SERVER,
    MANAGE_SERVERS,
    DELETE_OFFLINE_RECORD,
    CONFIGURE_KIDS_LIBRARIES,
    MANAGE_PARENTAL_PIN,
    TOGGLE_WIFI_ONLY_DOWNLOAD,
}

data class ParentalGateState(
    val leftOperand: Int,
    val rightOperand: Int,
    val action: ParentalGateAction,
    val usesPin: Boolean = false,
    val targetId: String? = null,
    val errorMessage: String? = null,
) {
    val expectedAnswer: Int get() = leftOperand * rightOperand
    val promptText: String
        get() = if (usesPin) "请输入 4 位家长 PIN 码" else "$leftOperand × $rightOperand = ?"
}

data class MobileUiState(
    val route: MobileRoute = MobileRoute.Tab(MobileTopTab.HOME),
    val backStack: List<MobileRoute> = emptyList(),
    val activeSheet: MobileSheet? = null,
    val playerTracksInitialTab: Int = 0,
    val isLoadingBootstrap: Boolean = true,
    val profiles: List<UserProfile> = emptyList(),
    val activeProfile: UserProfile = UserProfile(id = "default", name = "个人空间", isActive = true),
    val kidsModeActive: Boolean = false,
    val kidsBorrowingPersonalServer: Boolean = false,
    val parentLibrariesForKids: List<MediaLibraryView> = emptyList(),
    val parentServerIdForKids: String? = null,
    val pendingAddServerDraft: ImportedServerHint? = null,
    val pendingImportPayload: String? = null,
    val importedPendingServers: List<ImportedServerHint> = emptyList(),
    val servers: List<ServerProfile> = emptyList(),
    val activeServer: ServerProfile? = null,
    val capabilities: BackendCapabilities = BackendCapabilities(),
    val corePrefs: AppPreferences = AppPreferences(),
    val mobileSettings: MobileUserSettings = MobileUserSettings(),

    // Home
    val homeLoading: Boolean = false,
    val homeData: HomeData? = null,
    val homeError: String? = null,

    // Library
    val selectedLibraryId: String? = null,
    val libraryLoading: Boolean = false,
    val libraryItems: List<MediaCard> = emptyList(),
    val libraryTotalCount: Int = 0,
    val librarySort: LibrarySortOption = LibrarySortOption.DATE_ADDED,
    val librarySortAscending: Boolean = false,
    val libraryUnplayedOnly: Boolean = false,
    val libraryFavoritesOnly: Boolean = false,
    val libraryMinYear: Int? = null,
    val libraryMaxYear: Int? = null,
    val librarySelectedGenre: String? = null,
    val libraryAvailableGenres: List<String> = emptyList(),
    val libraryError: String? = null,

    // Search
    val searchQuery: String = "",
    val searchLoading: Boolean = false,
    val searchResults: List<MediaCard> = emptyList(),
    val recentSearches: List<String> = emptyList(),
    val searchError: String? = null,

    // Detail & Person
    val detailLoading: Boolean = false,
    val detail: ItemDetail? = null,
    val detailError: String? = null,
    val detailPrimaryEpisodeId: String? = null,
    val detailPrimaryEpisodeSources: List<MediaSourceSummary> = emptyList(),
    val detailPrimaryEpisodePreferredSourceId: String? = null,
    val detailSeasons: List<SeasonInfo> = emptyList(),
    val selectedSeasonId: String? = null,
    val detailEpisodes: List<EpisodeItem> = emptyList(),
    val detailEpisodesLoading: Boolean = false,
    val detailEpisodesError: String? = null,
    val personName: String = "",
    val personLoading: Boolean = false,
    val personItems: List<MediaCard> = emptyList(),

    // Routes & Updates
    val serverEndpoints: List<ServerEndpoint> = emptyList(),
    val routeProbeResults: List<EndpointProbeResult> = emptyList(),
    val routeProbing: Boolean = false,
    val updateChecking: Boolean = false,
    val updateInfo: AppUpdateInfo? = null,
    val updateError: String? = null,
    val playbackDiagnosticsSummary: PlaybackDiagnosticsSummary? = null,

    // Player session UI state
    val playerLoading: Boolean = false,
    val playerError: String? = null,
    val playerErrorCanBypassCellularCap: Boolean = false,
    val meteredPlaybackPauseNotice: Boolean = false,
    val activePlan: PlaybackPlan? = null,
    val playingOfflineRecord: OfflineDownloadRecord? = null,
    val episodeContext: EpisodePlaybackContext = EpisodePlaybackContext(),
    val playerSeasons: List<SeasonInfo> = emptyList(),
    val playerSelectedSeasonId: String? = null,
    val playerSeasonEpisodes: List<EpisodeItem> = emptyList(),
    val playerSeasonEpisodesLoading: Boolean = false,
    val playerSeasonEpisodesError: String? = null,
    val playerLocalSubtitles: List<LocalSubtitleAttachment> = emptyList(),
    val remoteSubtitleCandidates: List<RemoteSubtitleCandidate> = emptyList(),
    val remoteSubtitleSearching: Boolean = false,
    val audioOnlyMode: Boolean = false,
    val screenLocked: Boolean = false,
    val sleepTimerPreset: SleepTimerPreset = SleepTimerPreset.OFF,
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val isInPipMode: Boolean = false,
    val lastIntroSkipPositionMs: Long? = null,

    // Parental gate for Kids Mode exit / sensitive settings
    val parentalGate: ParentalGateState? = null,

    // Feedback toast (with optional single-tap undo action, e.g., mark watched undo)
    val toastMessage: String? = null,
    val toastIsError: Boolean = false,
    val toastActionLabel: String? = null,
)

/**
 * Production single-source UI state machine for Android Mobile with monotonic generation tokens
 * guarding every async load (server switch, profile switch, season switch, detail, search, playback)
 * against out-of-order responses and rapid double-taps.
 */
class MobileAppStateHolder(
    private val appContext: Context,
    val repository: EmbyRepository,
    val playerEngine: PlayerEngine,
    val sessionController: PlaybackSessionController,
    val appUpdater: AppUpdater,
    val prefsStore: MobilePreferencesStore,
    val offlineManager: MobileOfflineDownloadManager,
    val localSubtitleStore: LocalSubtitleStore,
    val appVersion: String,
    private val scope: CoroutineScope,
    private val ioScope: CoroutineScope = scope,
    private val onActiveServerChanged: () -> Unit,
) {
    @Volatile
    private var callbackOwnerToken: Any? = null

    @Volatile
    private var onPlaybackExitSyncCallback: () -> Unit = {}

    @Volatile
    private var onRequestNotificationPermissionCallback: () -> Unit = {}

    fun attachActivityCallbacks(
        ownerToken: Any,
        onPlaybackExitSync: () -> Unit,
        onRequestNotificationPermission: () -> Unit,
    ) {
        callbackOwnerToken = ownerToken
        onPlaybackExitSyncCallback = onPlaybackExitSync
        onRequestNotificationPermissionCallback = onRequestNotificationPermission
    }

    fun detachActivityCallbacks(ownerToken: Any) {
        if (callbackOwnerToken === ownerToken) {
            callbackOwnerToken = null
            onPlaybackExitSyncCallback = {}
            onRequestNotificationPermissionCallback = {}
        }
    }

    private val profileCoordinator = ProfileSessionCoordinator(repository)

    private val _uiState = MutableStateFlow(
        MobileUiState(
            mobileSettings = prefsStore.settings.value,
            aspectMode = prefsStore.settings.value.defaultAspectMode,
        ),
    )
    val uiState: StateFlow<MobileUiState> = _uiState.asStateFlow()

    // Monotonic generation tokens guarding every async operation from stale overwrites
    private val homeGen = AtomicLong(0L)
    private val libraryGen = AtomicLong(0L)
    private val detailGen = AtomicLong(0L)
    private val seasonGen = AtomicLong(0L)
    private val playerSeasonGen = AtomicLong(0L)
    private val searchGen = AtomicLong(0L)
    private val playbackGen = AtomicLong(0L)
    private val personGen = AtomicLong(0L)
    private val profileGen = AtomicLong(0L)
    private val serverSwitchGen = AtomicLong(0L)
    private val endpointGen = AtomicLong(0L)

    private var searchDebounceJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var progressReportJob: Job? = null
    private var toastClearJob: Job? = null
    private var plexPollJob: Job? = null
    private var subtitleOpJob: Job? = null
    private var serverSwitchJob: Job? = null
    private var introUndoClearJob: Job? = null
    private var pendingToastAction: (() -> Unit)? = null
    private var homeNeedsSilentRefresh: Boolean = false
    // Dedicated 1 Hz sleep-timer countdown flow isolated from root MobileUiState so active
    // sleep timers never trigger whole-app recomposition every second.
    private val _sleepTimerRemainingSec = MutableStateFlow<Int?>(null)
    val sleepTimerRemainingSec: StateFlow<Int?> = _sleepTimerRemainingSec.asStateFlow()

    private var parentalChallengeCounter: Int = 0
    private var parentalGateFailCount: Int = prefsStore.getParentalGateFailCount()
    private var parentalGateLockoutUntilMs: Long = prefsStore.getParentalGateLockoutUntilMs()
    private var parentalGateLockoutElapsedUntilMs: Long = run {
        val rem = clampParentalLockoutRemainingMs(
            lockoutUntilWallMs = parentalGateLockoutUntilMs,
            nowWallMs = System.currentTimeMillis(),
        )
        if (rem > 0L) SystemClock.elapsedRealtime() + rem else 0L
    }
    private var parentalGateGraceUntilMs: Long = 0L
    private var allLibsCursorOffsets: MutableMap<String, Int> = mutableMapOf()
    private var allLibsTotalCounts: MutableMap<String, Int> = mutableMapOf()
    private var allLibsExhausted: MutableSet<String> = mutableSetOf()

    private data class EpisodePlayedSnapshot(
        val episodeId: String,
        val played: Boolean,
        val resumePositionMs: Long,
        val playedPercentage: Double?,
        val durationMs: Long? = null,
    )

    private var lastSeriesPlayedSnapshots: Map<String, List<EpisodePlayedSnapshot>> = emptyMap()
    private var lastHandledEndedSessionId: String? = null
    // Tracks whether the host Activity is currently in the foreground (onStart..onStop).
    // When Bluetooth/lockscreen media controls resume playback while backgrounded in standard
    // video mode, we automatically promote to Audio-Only mode so MediaCodec never decodes 4K
    // video onto a detached surface and Activity teardown never tears down active audio.
    @Volatile
    private var isActivityInForeground: Boolean = true
    private var autoEnteredAudioOnlyFromBackground: Boolean = false
    // Suppresses stale offline bookmark writes/STOPPED flushes when the user explicitly marked
    // the currently loaded offline item/series as watched until playback is actively resumed.
    private var suppressedOfflineProgressRecordKey: String? = null
    // Snapshot of the Personal Space preferences before a Kids Readonly Borrow session temporarily
    // overrides subtitle style/libass/buffer preset inside the player; restored cleanly on exit.
    private var savedPersonalCorePrefsBeforeKidsSession: AppPreferences? = null
    // Session-level cellular cap exemption per server: once the user opts into "Original Quality"
    // on a direct-play-only server over 5G, consecutive auto-play next episodes, source switches,
    // and remote subtitle reloads stay smooth without hitting the 8 Mbps cap on every episode.
    private val sessionCellularBypassServerIds = mutableSetOf<String>()

    fun onActivityForegroundChanged(inForeground: Boolean) {
        isActivityInForeground = inForeground
        if (inForeground && autoEnteredAudioOnlyFromBackground) {
            autoEnteredAudioOnlyFromBackground = false
            val st = _uiState.value
            if (st.audioOnlyMode && st.route is MobileRoute.Player) {
                _uiState.update { it.copy(audioOnlyMode = false) }
                playerEngine.setVideoTrackDisabled(false)
            }
        }
    }

    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private fun normalizeDisplayProfile(profile: UserProfile): UserProfile {
        val clean = profile.name.trim()
        return if (clean.isEmpty() || clean == "默认成员" || clean.equals("Default", ignoreCase = true)) {
            profile.copy(name = "个人空间")
        } else {
            profile
        }
    }

    /**
     * Isolation profile id for offline caches & recent searches: guarantees Kids Mode always uses
     * its own isolated key even while safely borrowing authorized libraries from the personal server.
     */
    fun activeIsolationProfileId(): String {
        val st = _uiState.value
        val resolved = if (st.kidsModeActive) {
            prefsStore.getKidsProfileId() ?: "kids_space"
        } else {
            st.activeProfile.id
        }
        if (resolved.isNotBlank() && !st.kidsModeActive) {
            prefsStore.setLastActiveIsolationProfileId(resolved)
        }
        return resolved
    }

    fun shouldKeepAudioPlaybackAliveInBackground(): Boolean {
        val st = _uiState.value
        if (st.route !is MobileRoute.Player || !st.audioOnlyMode || st.activePlan == null) return false
        val pState = playerEngine.state.value
        return pState.transport != TransportState.IDLE && pState.transport != TransportState.ERROR
    }

    private fun resolveCellularMaxBitrateBps(bypassCellularCap: Boolean = false): Long? {
        val srvId = _uiState.value.activeServer?.id
        val sessionExempt = srvId != null && srvId in sessionCellularBypassServerIds
        return if (!bypassCellularCap && !sessionExempt && MobileNetworkHelper.isOnMeteredCellular(appContext)) {
            _uiState.value.mobileSettings.cellularQuality.maxBitrateBps
        } else {
            null
        }
    }

    init {
        scope.launch {
            prefsStore.settings.collect { next ->
                _uiState.update { it.copy(mobileSettings = next) }
            }
        }
        scope.launch {
            playerEngine.externalControlEvents.collect { evt ->
                when (evt) {
                    is io.github.luissuarez.frama.player.ExternalPlayerControlEvent.PlayPauseChanged -> {
                        val stNow = _uiState.value
                        val isOffline = stNow.playingOfflineRecord != null
                        if (!evt.isPaused) {
                            lastHandledEndedSessionId = null
                            suppressedOfflineProgressRecordKey = null
                            if (stNow.meteredPlaybackPauseNotice) {
                                // Enforce the 5G bitrate-cap gate even when resumed via Bluetooth
                                // headphones or lockscreen MediaSession controls.
                                if (!isActivityInForeground &&
                                    !stNow.audioOnlyMode &&
                                    stNow.route is MobileRoute.Player
                                ) {
                                    autoEnteredAudioOnlyFromBackground = true
                                    playerEngine.setVideoTrackDisabled(true)
                                    _uiState.update { it.copy(audioOnlyMode = true) }
                                }
                                resumePlaybackWithCellularCap()
                                return@collect
                            }
                            if (!isActivityInForeground &&
                                !stNow.audioOnlyMode &&
                                stNow.route is MobileRoute.Player
                            ) {
                                // Lockscreen/Bluetooth resumed playback while the Activity was
                                // backgrounded in regular video mode: promote cleanly to Audio-Only
                                // so video decoding stops immediately and background policies apply.
                                autoEnteredAudioOnlyFromBackground = true
                                playerEngine.setVideoTrackDisabled(true)
                                _uiState.update { it.copy(audioOnlyMode = true) }
                            }
                            if (isOffline && progressReportJob?.isActive != true) {
                                startPeriodicProgressReporter()
                            }
                            if (!stNow.playerLoading &&
                                shouldRebuildOnlineSessionOnSeekOrResume(
                                    isOffline = isOffline,
                                    isSessionTerminated = sessionController.isSessionTerminated(),
                                    transport = playerEngine.state.value.transport,
                                )
                            ) {
                                val targetItemId = stNow.activePlan?.itemId ?: (stNow.route as? MobileRoute.Player)?.itemId
                                val targetSourceId = stNow.activePlan?.mediaSourceId ?: (stNow.route as? MobileRoute.Player)?.mediaSourceId
                                if (!targetItemId.isNullOrBlank()) {
                                    val pos = playerEngine.currentPositionMs().coerceAtLeast(0L)
                                    val dur = playerEngine.state.value.durationMs.takeIf { it > 0L } ?: stNow.activePlan?.durationMs ?: 0L
                                    val restartFromZero = pos <= 1_000L || (dur > 0L && pos >= dur - 2_000L)
                                    playItem(
                                        itemId = targetItemId,
                                        mediaSourceId = targetSourceId,
                                        startFromBeginning = restartFromZero,
                                        preferOfflineCache = false,
                                        overrideResumePositionMs = if (restartFromZero) 0L else pos,
                                    )
                                    return@collect
                                }
                            }
                        }
                        sessionController.reportPaused(evt.isPaused)
                        checkpointOfflineInteraction()
                    }
                    is io.github.luissuarez.frama.player.ExternalPlayerControlEvent.Seeked -> {
                        val stNow = _uiState.value
                        val isOffline = stNow.playingOfflineRecord != null
                        lastHandledEndedSessionId = null
                        suppressedOfflineProgressRecordKey = null
                        if (stNow.meteredPlaybackPauseNotice) {
                            // Never let lockscreen/notification scrubbing buffer full-bitrate 4K
                            // ranges over 5G while the cellular pause gate is active.
                            resumePlaybackWithCellularCap(overrideResumeMs = evt.positionMs.coerceAtLeast(0L))
                            return@collect
                        }
                        if (isOffline && progressReportJob?.isActive != true) {
                            startPeriodicProgressReporter()
                        }
                        if (!stNow.playerLoading &&
                            shouldRebuildOnlineSessionOnSeekOrResume(
                                isOffline = isOffline,
                                isSessionTerminated = sessionController.isSessionTerminated(),
                                transport = playerEngine.state.value.transport,
                            )
                        ) {
                            val targetItemId = stNow.activePlan?.itemId ?: (stNow.route as? MobileRoute.Player)?.itemId
                            val targetSourceId = stNow.activePlan?.mediaSourceId ?: (stNow.route as? MobileRoute.Player)?.mediaSourceId
                            if (!targetItemId.isNullOrBlank()) {
                                val safePos = evt.positionMs.coerceAtLeast(0L)
                                playItem(
                                    itemId = targetItemId,
                                    mediaSourceId = targetSourceId,
                                    startFromBeginning = safePos <= 1_000L,
                                    preferOfflineCache = false,
                                    overrideResumePositionMs = safePos,
                                )
                                return@collect
                            }
                        }
                        sessionController.reportSeeked(evt.positionMs, evt.isPaused)
                        checkpointOfflineInteraction(evt.positionMs)
                    }
                }
            }
        }
        // Observe playback ENDED & sanitized failure reports on appScope (completely decoupled
        // from Compose WindowRecomposer) so background audio-only listening auto-advances episodes,
        // honors sleep timer, and persists hardware/network failure diagnostics to Rust SQLite.
        val cachedDeviceCapabilities by lazy { AndroidDeviceCapabilityProbe.probe(appContext) }
        var lastRecordedFailureReportId = -1L
        scope.launch {
            playerEngine.state.collect { st ->
                val report = st.lastFailureReport
                if (report != null && report.reportId != lastRecordedFailureReportId) {
                    lastRecordedFailureReportId = report.reportId
                    val caps = cachedDeviceCapabilities
                    sessionController.recordPlaybackFailureManaged(
                        reportId = report.reportId,
                        input = PlaybackFailureSampleInput(
                            category = report.category,
                            errorCode = report.errorCode,
                            videoCodec = report.videoCodec,
                            audioCodec = report.audioCodec,
                            container = report.container,
                            hdrFormat = report.hdrFormat,
                            deviceAbi = caps.primaryAbi,
                            memoryTier = caps.memoryTier.storageKey,
                            androidSdk = caps.androidSdk,
                            usedLocalRelay = report.usedLocalRelay,
                            assLibassEnabled = report.assLibassEnabled,
                            autoFrameRateEnabled = report.autoFrameRateEnabled,
                        ),
                    )
                }
                val activePlan = _uiState.value.activePlan
                if (st.transport == TransportState.ENDED &&
                    _uiState.value.route is MobileRoute.Player &&
                    activePlan != null &&
                    lastHandledEndedSessionId != activePlan.playSessionId
                ) {
                    lastHandledEndedSessionId = activePlan.playSessionId
                    handlePlaybackEnded()
                }
            }
        }
    }

    fun bootstrap() {
        val gen = profileGen.incrementAndGet()
        scope.launch {
            _uiState.update { it.copy(isLoadingBootstrap = true) }
            runCatchingCancellable {
                val rawProfiles = repository.listProfiles()
                val profiles = rawProfiles.map(::normalizeDisplayProfile)
                var activeProfile = profiles.firstOrNull { it.isActive }
                    ?: profiles.firstOrNull()
                    ?: UserProfile("default", "个人空间", true)
                val kidsSettingOn = prefsStore.settings.value.kidsModeEnabled
                var kidsActive = isKidsProfile(activeProfile) || kidsSettingOn
                if (isKidsProfile(activeProfile)) {
                    prefsStore.setKidsProfileId(activeProfile.id)
                }
                var servers = repository.listServers()
                var kidsBorrowing = false
                val allowedKidsLibs = prefsStore.settings.value.kidsAllowedLibraryIds
                val kidsAuthServerId = prefsStore.settings.value.kidsAuthorizedServerId
                val canBorrowAuthorizedServer: (List<ServerProfile>) -> Boolean = { srvList ->
                    allowedKidsLibs.isNotEmpty() &&
                        !kidsAuthServerId.isNullOrBlank() &&
                        srvList.any { it.id == kidsAuthServerId }
                }
                if (kidsActive && !isKidsProfile(activeProfile) && !canBorrowAuthorizedServer(servers)) {
                    // Fail-closed recovery: if a previous process was killed while temporarily inspecting
                    // personal space OR the authorized server was removed / libraries cleared, NEVER expose
                    // another personal server under a Kids Mode banner — force-switch back to Kids!
                    if (!kidsAuthServerId.isNullOrBlank() && servers.none { it.id == kidsAuthServerId }) {
                        prefsStore.updateSettings {
                            it.copy(kidsAllowedLibraryIds = emptySet(), kidsAuthorizedServerId = null)
                        }
                        prefsStore.clearParentLibrariesSnapshot()
                    }
                    val kidsProfile = profiles.firstOrNull(::isKidsProfile)
                        ?: repository.createProfile(KIDS_PROFILE_NAME)
                    prefsStore.setKidsProfileId(kidsProfile.id)
                    repository.exitKidsReadonlyBorrow(kidsProfile.id)
                    activeProfile = kidsProfile
                    servers = repository.listServers()
                    kidsBorrowing = false
                } else if (kidsActive && servers.isEmpty() && allowedKidsLibs.isNotEmpty() && !kidsAuthServerId.isNullOrBlank()) {
                    // Atomically lock Kids read-only borrow, switch profile, and activate ONLY the
                    // authorized server inside Rust Core (zero write race window, zero self-lock).
                    val personal = profiles.firstOrNull { !isKidsProfile(it) }
                    if (personal != null && personal.id != activeProfile.id) {
                        val borrowed = runCatchingCancellable {
                            repository.enterKidsReadonlyBorrow(
                                personalProfileId = personal.id,
                                authorizedServerId = kidsAuthServerId,
                                fallbackKidsProfileId = activeProfile.id,
                            )
                        }.getOrNull()
                        if (borrowed != null && borrowed.any { it.isActive && it.id == kidsAuthServerId }) {
                            servers = borrowed
                            kidsBorrowing = true
                        } else {
                            // Authorized personal server no longer exists or failed: Rust already rolled back.
                            prefsStore.updateSettings {
                                it.copy(kidsAllowedLibraryIds = emptySet(), kidsAuthorizedServerId = null)
                            }
                            prefsStore.clearParentLibrariesSnapshot()
                            kidsBorrowing = false
                        }
                    }
                } else if (kidsActive && servers.isEmpty() && allowedKidsLibs.isNotEmpty()) {
                    // Purge orphaned library IDs when `kidsAuthorizedServerId` is missing so cold
                    // starts never loop on a broken borrow binding.
                    prefsStore.updateSettings {
                        it.copy(kidsAllowedLibraryIds = emptySet(), kidsAuthorizedServerId = null)
                    }
                    prefsStore.clearParentLibrariesSnapshot()
                    kidsBorrowing = false
                } else if (kidsActive && !isKidsProfile(activeProfile) && canBorrowAuthorizedServer(servers)) {
                    val kidsProfile = profiles.firstOrNull(::isKidsProfile)
                        ?: repository.createProfile(KIDS_PROFILE_NAME)
                    prefsStore.setKidsProfileId(kidsProfile.id)
                    val borrowed = runCatchingCancellable {
                        repository.enterKidsReadonlyBorrow(
                            personalProfileId = activeProfile.id,
                            authorizedServerId = kidsAuthServerId!!,
                            fallbackKidsProfileId = kidsProfile.id,
                        )
                    }.getOrNull()
                    if (borrowed != null && borrowed.any { it.isActive && it.id == kidsAuthServerId }) {
                        servers = borrowed
                        kidsBorrowing = true
                    } else {
                        repository.exitKidsReadonlyBorrow(kidsProfile.id)
                        activeProfile = kidsProfile
                        servers = repository.listServers()
                        kidsBorrowing = false
                    }
                }
                if (profileGen.get() != gen) return@launch
                // Each branch above already maintained Rust Core's atomic borrow lock via
                // `enterKidsReadonlyBorrow` / `exitKidsReadonlyBorrow`; never blindly overwrite it
                // before `profileGen` verification.
                val activeServer = servers.firstOrNull { it.isActive } ?: servers.firstOrNull()
                val caps = activeServer?.let { repository.getBackendCapabilities(it.serverKind) }
                    ?: BackendCapabilities()
                val corePrefs = runCatchingCancellable { repository.getAppPreferences() }.getOrDefault(AppPreferences())
                val isolationProfileId = if (kidsActive) {
                    prefsStore.getKidsProfileId() ?: "kids_space"
                } else {
                    activeProfile.id
                }
                val recent = prefsStore.getRecentSearches(isolationProfileId)
                val persistedPendingImports = prefsStore.getImportedPendingServers(isolationProfileId)
                playerEngine.setBufferPreset(corePrefs.defaultBufferPreset)
                playerEngine.applySubtitleAppearance(corePrefs.subtitleAppearance)
                playerEngine.setAssLibassEnabled(corePrefs.enableAssLibass)
                playerEngine.setVideoAspectMode(prefsStore.settings.value.defaultAspectMode)
                playerEngine.setPreferChineseSubtitle(prefsStore.settings.value.preferChineseSubtitle)

                if (profileGen.get() != gen) return@launch
                _uiState.update {
                    it.copy(
                        isLoadingBootstrap = false,
                        profiles = profiles,
                        activeProfile = if (kidsBorrowing) {
                            UserProfile(
                                id = isolationProfileId,
                                name = KIDS_PROFILE_NAME,
                                isActive = true,
                            )
                        } else {
                            activeProfile
                        },
                        kidsModeActive = kidsActive,
                        kidsBorrowingPersonalServer = kidsBorrowing,
                        servers = servers,
                        activeServer = activeServer,
                        capabilities = caps,
                        corePrefs = corePrefs,
                        recentSearches = recent,
                        importedPendingServers = persistedPendingImports,
                        activeSheet = if (servers.isEmpty() && !kidsActive) MobileSheet.ADD_SERVER else null,
                    )
                }
                onActiveServerChanged()
                if (activeServer != null) {
                    loadHome()
                    loadServerEndpoints(activeServer.id)
                    offlineManager.resumeWifiPausedDownloads(
                        activeProfileId = isolationProfileId,
                        activeServerId = activeServer.id,
                    )
                    if (corePrefs.autoCheckUpdate) {
                        scope.launch {
                            delay(3_500L)
                            val channel = _uiState.value.mobileSettings.updateChannel
                            val checkResult = runCatchingCancellable {
                                if (channel == "github") {
                                    repository.checkAppUpdate(
                                        currentVersion = appVersion,
                                        preferredAbi = appUpdater.preferredAbi,
                                        customSourceUrl = GITHUB_DIRECT_RELEASE_URL,
                                    )
                                } else {
                                    repository.checkAppUpdateAuto(appVersion, appUpdater.preferredAbi)
                                }
                            }.getOrNull()
                            checkResult?.takeIf { it.hasUpdate && !it.isDismissed }?.let { info ->
                                _uiState.update { s -> s.copy(updateInfo = info) }
                            }
                        }
                    }
                }
            }.onFailure { err ->
                if (profileGen.get() != gen) return@launch
                _uiState.update {
                    it.copy(
                        isLoadingBootstrap = false,
                        homeError = redactSensitiveText(err.message ?: "初始化失败，请重试"),
                    )
                }
            }
        }
    }

    fun showToast(
        message: String,
        isError: Boolean = false,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        val safe = redactSensitiveText(message)
        pendingToastAction = if (actionLabel != null && onAction != null) onAction else null
        _uiState.update {
            it.copy(
                toastMessage = safe,
                toastIsError = isError,
                toastActionLabel = if (onAction != null) actionLabel else null,
            )
        }
        toastClearJob?.cancel()
        toastClearJob = scope.launch {
            delay(if (onAction != null) 4_200L else 2_800L)
            pendingToastAction = null
            _uiState.update { it.copy(toastMessage = null, toastActionLabel = null) }
        }
    }

    fun invokeToastAction() {
        val action = pendingToastAction
        dismissToast()
        action?.invoke()
    }

    fun dismissToast() {
        toastClearJob?.cancel()
        toastClearJob = null
        pendingToastAction = null
        _uiState.update { it.copy(toastMessage = null, toastActionLabel = null) }
    }

    fun onNetworkRestored(alreadyResumedDownloads: Int = 0) {
        // Clear session-only cellular original-quality overrides whenever returning to unmetered Wi-Fi.
        if (!MobileNetworkHelper.isOnMeteredCellular(appContext)) {
            sessionCellularBypassServerIds.clear()
        }
        val resumed = if (alreadyResumedDownloads > 0) {
            alreadyResumedDownloads
        } else {
            offlineManager.resumeWifiPausedDownloads(
                activeProfileId = activeIsolationProfileId(),
                activeServerId = _uiState.value.activeServer?.id,
            )
        }
        if (resumed > 0) {
            showToast("已恢复 Wi-Fi，自动续传 $resumed 项离线缓存")
        }
        val st = _uiState.value
        if (st.activeServer == null) return
        when (val r = st.route) {
            is MobileRoute.Tab -> when (r.tab) {
                MobileTopTab.HOME -> if (st.homeError != null || st.homeData == null) loadHome()
                MobileTopTab.LIBRARY -> if (st.libraryError != null) loadLibraryItems(reset = true)
                else -> Unit
            }
            is MobileRoute.Detail -> if (st.detailError != null) loadDetail(r.itemId)
            is MobileRoute.Player -> {
                // Auto-recover from transient tunnel/outage playback failure once connectivity returns,
                // covering BOTH resolution-stage errors (`uiState.playerError`) AND mid-stream Media3
                // errors (`playerEngine.state.value.errorMessage`), AND also auto-recovering a 5G
                // bitrate-cap screen once the phone returns to unmetered Wi-Fi.
                val blockedByStillOnMeteredCap =
                    st.playerErrorCanBypassCellularCap && MobileNetworkHelper.isOnMeteredCellular(appContext)
                val hasRecoverablePlayerErr =
                    (st.playerError != null || playerEngine.state.value.errorMessage != null) &&
                        !blockedByStillOnMeteredCap
                if (hasRecoverablePlayerErr && !st.playerLoading && st.playingOfflineRecord == null) {
                    val matchingPlan = st.activePlan?.takeIf { it.itemId == r.itemId }
                    val targetSourceId = matchingPlan?.mediaSourceId?.takeIf { it.isNotBlank() } ?: r.mediaSourceId
                    val resumePosMs = if (matchingPlan != null) {
                        playerEngine.currentPositionMs().takeIf { it > 0L }
                    } else {
                        null
                    }
                    showToast("网络已恢复，正在自动续播...")
                    playItem(
                        itemId = r.itemId,
                        mediaSourceId = targetSourceId,
                        preferOfflineCache = false,
                        overrideResumePositionMs = resumePosMs,
                    )
                }
            }
            else -> Unit
        }
    }

    /**
     * Real-time Wi-Fi -> metered cellular/hotspot handoff protection:
     * if actively streaming an online (non-offline) video under a capped cellular quality tier
     * and the current server isn't session-exempted, immediately pause playback and present
     * one-tap options (auto-cap downscale / original once / always original on cellular).
     */
    fun onMeteredNetworkEntered() {
        val st = _uiState.value
        if (st.route !is MobileRoute.Player || st.playingOfflineRecord != null || st.activePlan == null) return
        if (st.playerError != null || st.meteredPlaybackPauseNotice) return
        val capBps = resolveCellularMaxBitrateBps(bypassCellularCap = false) ?: return
        val activeTransport = playerEngine.state.value.transport
        if (activeTransport == TransportState.IDLE || activeTransport == TransportState.ERROR) return
        // Only allow uninterrupted playback on metered cellular when the active stream's bitrate
        // is KNOWN and strictly within the user's cellular cap. For progressive interleaved MKV/MP4
        // streams exceeding the cap (or with unknown bitrate), even Audio-Only mode downloads the
        // full 4K video bytes over the network, so it MUST pause & gate to protect cellular quota!
        if (isActivePlanWithinCellularCap(st.activePlan, capBps)) {
            showToast("已切至移动网络（当前流码率在省流限额内）")
            return
        }
        playerEngine.pause()
        sessionController.reportPaused(true)
        _uiState.update { it.copy(meteredPlaybackPauseNotice = true) }
        if (st.audioOnlyMode) {
            showToast("已切至移动网络，为防高码率视频流消耗流量已暂停播放")
        }
    }

    fun resumePlaybackWithCellularCap(overrideResumeMs: Long? = null) {
        val st = _uiState.value
        val route = st.route as? MobileRoute.Player ?: return
        val resumePosMs = (overrideResumeMs ?: playerEngine.currentPositionMs()).coerceAtLeast(0L)
        val capBps = st.mobileSettings.cellularQuality.maxBitrateBps
        val targetItemId = st.activePlan?.itemId?.takeIf { it.isNotBlank() } ?: route.itemId
        val targetSourceId = resolveCellularResumeMediaSourceId(
            plan = st.activePlan,
            fallbackSourceId = route.mediaSourceId,
            cellularCapBps = capBps,
        )
        _uiState.update { it.copy(meteredPlaybackPauseNotice = false) }
        playItem(
            itemId = targetItemId,
            mediaSourceId = targetSourceId,
            bypassCellularCap = false,
            preferOfflineCache = false,
            overrideResumePositionMs = resumePosMs,
        )
    }

    fun resumePlaybackOriginalOnCellular() {
        _uiState.value.activeServer?.id?.let { sessionCellularBypassServerIds += it }
        _uiState.update { it.copy(meteredPlaybackPauseNotice = false) }
        playerEngine.play()
        sessionController.reportPaused(false)
        showToast("本次继续原画播放")
    }

    fun persistOriginalCellularAndResume() {
        updateCellularQuality(CellularQualityTier.ORIGINAL)
        _uiState.update { it.copy(meteredPlaybackPauseNotice = false) }
        playerEngine.play()
        sessionController.reportPaused(false)
        showToast("已记住：移动网络始终原画播放")
    }

    fun dismissMeteredNoticeAndExitPlayer() {
        _uiState.update { it.copy(meteredPlaybackPauseNotice = false) }
        exitPlayer()
    }

    fun requestToggleWifiOnlyDownload(nextEnabled: Boolean) {
        if (_uiState.value.kidsModeActive) {
            requestProtectedAction(
                ParentalGateAction.TOGGLE_WIFI_ONLY_DOWNLOAD,
                targetId = if (nextEnabled) "true" else "false",
            )
            return
        }
        updateWifiOnlyDownload(nextEnabled)
        showToast(if (nextEnabled) "已开启仅 Wi-Fi 缓存保护" else "已允许 5G/移动网络缓存")
    }

    fun clearParentalGateGrace() {
        parentalGateGraceUntilMs = 0L
    }

    fun requestProtectedAction(action: ParentalGateAction, targetId: String? = null) {
        val needsGate = _uiState.value.kidsModeActive || action == ParentalGateAction.MANAGE_PARENTAL_PIN
        if (!needsGate) {
            executeProtectedAction(action, targetId)
            return
        }
        // Short 60s parent session grace window applies ONLY to low-risk Settings-tab actions while
        // the parent remains inside Settings; leaving Settings, entering playback, or backgrounding
        // immediately revokes grace. High-risk mutations (Exiting Kids Mode, PIN management,
        // authorizing libraries, adding servers, or deleting offline caches) ALWAYS require explicit auth.
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val currentlyInSettings = (_uiState.value.route as? MobileRoute.Tab)?.tab == MobileTopTab.SETTINGS
        val eligibleForGrace = currentlyInSettings &&
            (action == ParentalGateAction.MANAGE_SERVERS ||
                action == ParentalGateAction.TOGGLE_WIFI_ONLY_DOWNLOAD ||
                action == ParentalGateAction.OPEN_SETTINGS)
        if (eligibleForGrace && nowElapsedMs < parentalGateGraceUntilMs) {
            executeProtectedAction(action, targetId)
            return
        }
        val usePin = _uiState.value.mobileSettings.hasParentalPin
        parentalChallengeCounter += 1
        val pairs = listOf(3 to 7, 4 to 8, 6 to 7, 5 to 9, 7 to 8, 6 to 9, 4 to 7, 8 to 9)
        val (a, b) = pairs[parentalChallengeCounter % pairs.size]
        _uiState.update {
            it.copy(
                activeSheet = null,
                parentalGate = ParentalGateState(
                    leftOperand = a,
                    rightOperand = b,
                    action = action,
                    usesPin = usePin,
                    targetId = targetId,
                ),
            )
        }
    }

    private fun deleteOfflineRecordSafely(recordKey: String) {
        if (_uiState.value.playingOfflineRecord?.key == recordKey) {
            // Release decoder & exit player BEFORE unlinking the actively played `.media` file
            // so Media3 never hits IOException on seek/resume after deletion.
            exitPlayer()
        }
        offlineManager.cancelAndDelete(recordKey)
    }

    fun requestDeleteOfflineRecord(recordKey: String) {
        if (_uiState.value.kidsModeActive) {
            requestProtectedAction(ParentalGateAction.DELETE_OFFLINE_RECORD, targetId = recordKey)
        } else {
            deleteOfflineRecordSafely(recordKey)
        }
    }

    fun submitParentalGateAnswer(rawAnswer: String): Boolean {
        val gate = _uiState.value.parentalGate ?: return false
        val nowWallMs = System.currentTimeMillis()
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val remainMs = (parentalGateLockoutElapsedUntilMs - nowElapsedMs).coerceIn(0L, PARENTAL_LOCKOUT_MS)
        if (remainMs > 0L) {
            val remainSec = ((remainMs + 999L) / 1_000L).coerceAtLeast(1L)
            _uiState.update {
                it.copy(parentalGate = gate.copy(errorMessage = "尝试次数过多，请 ${remainSec} 秒后再试"))
            }
            return false
        }
        val passed = if (gate.usesPin) {
            prefsStore.verifyParentalPin(rawAnswer)
        } else {
            rawAnswer.trim().toIntOrNull() == gate.expectedAnswer
        }
        if (!passed) {
            parentalGateFailCount += 1
            if (parentalGateFailCount >= 5) {
                parentalGateFailCount = 0
                parentalGateLockoutUntilMs = nowWallMs + PARENTAL_LOCKOUT_MS
                parentalGateLockoutElapsedUntilMs = nowElapsedMs + PARENTAL_LOCKOUT_MS
            }
            prefsStore.saveParentalGateThrottle(parentalGateFailCount, parentalGateLockoutUntilMs)
            val msg = if (nowElapsedMs < parentalGateLockoutElapsedUntilMs) {
                "连续输错 5 次，请 30 秒后再试"
            } else if (gate.usesPin) {
                "PIN 码不正确，请重试"
            } else {
                "答案不对，请重新计算"
            }
            _uiState.update {
                it.copy(parentalGate = gate.copy(errorMessage = msg))
            }
            return false
        }
        parentalGateFailCount = 0
        parentalGateLockoutUntilMs = 0L
        parentalGateLockoutElapsedUntilMs = 0L
        parentalGateGraceUntilMs = when (gate.action) {
            ParentalGateAction.OPEN_SETTINGS,
            ParentalGateAction.MANAGE_SERVERS,
            ParentalGateAction.TOGGLE_WIFI_ONLY_DOWNLOAD,
            -> nowElapsedMs + 60_000L
            else -> 0L
        }
        prefsStore.clearParentalGateThrottle()
        _uiState.update { it.copy(parentalGate = null) }
        executeProtectedAction(gate.action, gate.targetId)
        return true
    }

    fun dismissParentalGate() {
        _uiState.update { it.copy(parentalGate = null) }
    }

    private fun executeProtectedAction(action: ParentalGateAction, targetId: String? = null) {
        when (action) {
            ParentalGateAction.EXIT_KIDS_MODE -> switchKidsMode(false)
            ParentalGateAction.OPEN_SETTINGS -> selectTabInternal(MobileTopTab.SETTINGS)
            ParentalGateAction.OPEN_ADD_SERVER -> openSheetInternal(MobileSheet.ADD_SERVER)
            ParentalGateAction.MANAGE_SERVERS -> openSheetInternal(MobileSheet.SERVER_SWITCHER)
            ParentalGateAction.CONFIGURE_KIDS_LIBRARIES -> openKidsLibraryAuthSheet(bypassGate = true)
            ParentalGateAction.MANAGE_PARENTAL_PIN -> openKidsLibraryAuthSheet(bypassGate = true)
            ParentalGateAction.TOGGLE_WIFI_ONLY_DOWNLOAD -> {
                val next = targetId == "true"
                updateWifiOnlyDownload(next)
                showToast(if (next) "已开启仅 Wi-Fi 缓存保护" else "已允许 5G/移动网络缓存")
            }
            ParentalGateAction.DELETE_OFFLINE_RECORD -> {
                if (!targetId.isNullOrBlank()) {
                    deleteOfflineRecordSafely(targetId)
                    showToast("已删除离线缓存")
                }
            }
        }
    }

    fun openKidsLibraryAuthSheet(bypassGate: Boolean = false) {
        if (!bypassGate && (_uiState.value.kidsModeActive || _uiState.value.mobileSettings.hasParentalPin)) {
            requestProtectedAction(ParentalGateAction.MANAGE_PARENTAL_PIN)
            return
        }
        openSheetInternal(MobileSheet.KIDS_LIBRARY_AUTH)
        if (_uiState.value.parentLibrariesForKids.isEmpty()) {
            // Fast & safe path: load persisted personal-space library snapshot WITHOUT touching
            // SQLite active_profile at all (zero kill-race exposure).
            val (cachedLibs, cachedSrvId) = prefsStore.getParentLibrariesSnapshot()
            if (cachedLibs.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        parentLibrariesForKids = cachedLibs,
                        parentServerIdForKids = cachedSrvId ?: it.parentServerIdForKids,
                    )
                }
                return
            }
            val startProfileGen = profileGen.get()
            scope.launch {
                val fetched: Pair<List<MediaLibraryView>, String?> = runCatchingCancellable {
                    val stNow = _uiState.value
                    if (stNow.kidsModeActive && !stNow.kidsBorrowingPersonalServer) {
                        // Read-only Rust lookup of Personal Space libraries WITHOUT switching
                        // SQLite `local_profiles.is_active` (zero cross-profile race or kill hazard).
                        val personal = stNow.profiles.firstOrNull { !isKidsProfile(it) }
                        if (personal != null) {
                            val snap = repository.listProfileHomeLibraries(personal.id)
                            if (snap != null && snap.second.isNotEmpty()) {
                                prefsStore.saveParentLibrariesSnapshot(snap.first, snap.second)
                                snap.second to snap.first
                            } else {
                                emptyList<MediaLibraryView>() to null
                            }
                        } else {
                            emptyList<MediaLibraryView>() to null
                        }
                    } else {
                        val libs = repository.getHomeData().libraries
                        val srvId = stNow.activeServer?.id
                        if (!srvId.isNullOrBlank() && libs.isNotEmpty()) {
                            prefsStore.saveParentLibrariesSnapshot(srvId, libs)
                        }
                        libs to srvId
                    }
                }.getOrDefault(emptyList<MediaLibraryView>() to null)
                val (libs, parentSrvId) = fetched
                if (profileGen.get() == startProfileGen && libs.isNotEmpty()) {
                    _uiState.update {
                        it.copy(
                            parentLibrariesForKids = libs,
                            parentServerIdForKids = parentSrvId ?: it.parentServerIdForKids,
                        )
                    }
                }
            }
        }
    }

    fun saveKidsAuthorizedLibraries(libraryIds: Set<String>) {
        val stNow = _uiState.value
        val targetServerId = stNow.parentServerIdForKids
            ?: (if (!stNow.kidsModeActive) stNow.activeServer?.id else null)
            ?: prefsStore.settings.value.kidsAuthorizedServerId
        val availableLibs = stNow.parentLibrariesForKids.ifEmpty {
            if (!stNow.kidsModeActive) stNow.homeData?.libraries.orEmpty() else emptyList()
        }
        val availableIds = availableLibs.map { it.id }.toSet()
        val normalizedIds = if (targetServerId.isNullOrBlank() || availableIds.isEmpty()) {
            emptySet()
        } else {
            libraryIds intersect availableIds
        }
        prefsStore.updateSettings {
            it.copy(
                kidsAllowedLibraryIds = normalizedIds,
                kidsAuthorizedServerId = if (normalizedIds.isEmpty()) null else targetServerId,
            )
        }
        closeSheet()
        val hasDedicatedKidsServer = _uiState.value.kidsModeActive &&
            !_uiState.value.kidsBorrowingPersonalServer &&
            _uiState.value.activeServer != null
        if (_uiState.value.kidsModeActive && !hasDedicatedKidsServer) {
            switchKidsMode(enableKids = true)
        } else if (hasDedicatedKidsServer) {
            showToast(
                if (normalizedIds.isEmpty()) {
                    "已清空主空间授权；当前仍使用独立儿童服务器"
                } else {
                    "已保存 ${normalizedIds.size} 个主空间授权；当前优先使用独立儿童服务器"
                },
            )
        } else {
            showToast(
                if (normalizedIds.isEmpty()) "已清空儿童授权片库" else "已授权 ${normalizedIds.size} 个片库供儿童空间使用",
            )
        }
    }

    fun setImportedPendingServers(servers: List<ImportedServerHint>) {
        val cleaned = servers.map { hint -> hint.copy(proxyUrl = null) }
        prefsStore.saveImportedPendingServers(activeIsolationProfileId(), cleaned)
        _uiState.update {
            it.copy(importedPendingServers = cleaned)
        }
    }

    fun openConfigTransferWithPayload(payload: String) {
        _uiState.update { it.copy(pendingImportPayload = payload.trim()) }
        openSheet(MobileSheet.CONFIG_TRANSFER)
    }

    fun consumePendingImportPayload(): String? {
        val raw = _uiState.value.pendingImportPayload
        if (raw != null) {
            _uiState.update { it.copy(pendingImportPayload = null) }
        }
        return raw
    }

    fun prefillAddServerFromImport(hint: ImportedServerHint) {
        _uiState.update {
            it.copy(pendingAddServerDraft = hint.copy(proxyUrl = null))
        }
        openSheet(MobileSheet.ADD_SERVER)
    }

    fun consumePendingAddServerDraft(): ImportedServerHint? {
        val draft = _uiState.value.pendingAddServerDraft
        if (draft != null) {
            _uiState.update { it.copy(pendingAddServerDraft = null) }
        }
        return draft
    }

    fun updateParentalPin(newPin: String?): Boolean {
        // Parental PIN lives strictly in local device MobilePreferencesStore (never touches Personal
        // Space SQLite) and its UI entry is already gated by ParentalGateAction.MANAGE_PARENTAL_PIN.
        val ok = prefsStore.setParentalPin(newPin)
        if (ok) {
            showToast(if (newPin.isNullOrBlank()) "已清除家长 PIN，恢复算术防误触锁" else "已保存 4 位家长 PIN 码")
        } else {
            showToast("请输入 4 位数字 PIN 码", isError = true)
        }
        return ok
    }

    /**
     * Launch an async user action (login, verify, push-to-TV, config transfer) on the state
     * holder's lifecycle-safe scope so configuration changes or sheet recompositions never drop
     * an in-flight operation.
     */
    fun launchAction(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)

    fun openSheet(sheet: MobileSheet?, initialTracksTab: Int = 0) {
        if (_uiState.value.kidsModeActive) {
            when (sheet) {
                MobileSheet.ADD_SERVER -> {
                    requestProtectedAction(ParentalGateAction.OPEN_ADD_SERVER)
                    return
                }
                MobileSheet.SERVER_SWITCHER -> {
                    requestProtectedAction(ParentalGateAction.MANAGE_SERVERS)
                    return
                }
                MobileSheet.KIDS_LIBRARY_AUTH -> {
                    requestProtectedAction(ParentalGateAction.CONFIGURE_KIDS_LIBRARIES)
                    return
                }
                else -> Unit
            }
        }
        openSheetInternal(sheet, initialTracksTab)
    }

    private fun openSheetInternal(sheet: MobileSheet?, initialTracksTab: Int = 0) {
        if (sheet == MobileSheet.OFFLINE_MANAGER && _uiState.value.route is MobileRoute.Player) {
            playerEngine.pause()
            if (_uiState.value.playingOfflineRecord != null) {
                checkpointActiveOfflineProgress(markStopped = false)
            } else {
                sessionController.reportPaused(true)
            }
        }
        _uiState.update {
            it.copy(
                activeSheet = sheet,
                playerTracksInitialTab = if (sheet == MobileSheet.PLAYER_TRACKS) initialTracksTab.coerceIn(0, 2) else 0,
            )
        }
        if (sheet == MobileSheet.OTA_UPDATE && _uiState.value.updateInfo == null) {
            checkForUpdates(manual = true)
        }
        if (sheet == MobileSheet.PLAYER_EPISODES) {
            ensurePlayerSeasonsLoaded()
        }
        if (sheet == MobileSheet.PLAYER_DIAGNOSTICS) {
            refreshPlaybackDiagnosticsSummary()
        }
    }

    fun refreshPlaybackDiagnosticsSummary() {
        scope.launch {
            val summary = runCatchingCancellable {
                repository.getPlaybackDiagnosticsSummary()
            }.getOrNull()
            if (summary != null) {
                _uiState.update { it.copy(playbackDiagnosticsSummary = summary) }
            }
        }
    }

    fun clearPlaybackDiagnosticsSamples() {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童只读模式下暂不可清空诊断样本", isError = true)
            return
        }
        scope.launch {
            runCatchingCancellable {
                val cleared = repository.clearPlaybackFailureSamples()
                val summary = repository.getPlaybackDiagnosticsSummary()
                cleared to summary
            }.onSuccess { (cleared, summary) ->
                _uiState.update { it.copy(playbackDiagnosticsSummary = summary) }
                showToast(if (cleared > 0) "已清空 $cleared 条播放诊断样本" else "当前无历史诊断样本")
            }.onFailure { err ->
                showToast(redactSensitiveText(err.message ?: "清空诊断样本失败"), isError = true)
            }
        }
    }

    fun closeSheet() {
        _uiState.update { it.copy(activeSheet = null) }
    }

    fun selectTab(tab: MobileTopTab) {
        if (tab == MobileTopTab.SETTINGS && _uiState.value.kidsModeActive) {
            requestProtectedAction(ParentalGateAction.OPEN_SETTINGS)
            return
        }
        selectTabInternal(tab)
    }

    private fun dismissTransientToastIfNonActionable() {
        if (_uiState.value.toastActionLabel == null && _uiState.value.toastMessage != null) {
            dismissToast()
        }
    }

    private fun selectTabInternal(tab: MobileTopTab) {
        if (tab != MobileTopTab.SETTINGS) {
            parentalGateGraceUntilMs = 0L
        }
        if (_uiState.value.route is MobileRoute.Player) {
            exitPlayer()
        }
        dismissTransientToastIfNonActionable()
        _uiState.update {
            it.copy(
                route = MobileRoute.Tab(tab),
                backStack = emptyList(),
                activeSheet = null,
            )
        }
        when (tab) {
            MobileTopTab.HOME -> {
                if (_uiState.value.activeServer != null) {
                    if (_uiState.value.homeData == null) {
                        loadHome()
                    } else if (homeNeedsSilentRefresh) {
                        homeNeedsSilentRefresh = false
                        loadHome(silent = true)
                    }
                }
            }
            MobileTopTab.LIBRARY -> {
                val libs = _uiState.value.homeData?.libraries.orEmpty()
                val curLib = _uiState.value.selectedLibraryId ?: libs.firstOrNull()?.id
                if (curLib != null && (_uiState.value.libraryItems.isEmpty() || _uiState.value.selectedLibraryId != curLib)) {
                    selectLibrary(curLib)
                }
            }
            MobileTopTab.SETTINGS -> {
                _uiState.value.activeServer?.id?.let(::loadServerEndpoints)
                refreshPlaybackDiagnosticsSummary()
            }
            MobileTopTab.SEARCH -> Unit
        }
    }

    fun openDetail(itemId: String) {
        parentalGateGraceUntilMs = 0L
        if (_uiState.value.route is MobileRoute.Player) {
            exitPlayer()
        }
        dismissTransientToastIfNonActionable()
        val current = _uiState.value.route
        val nextStack = if (current is MobileRoute.Player) {
            _uiState.value.backStack
        } else {
            _uiState.value.backStack + current
        }
        // Record debounced search keyword into Recent Searches as soon as user opens a search hit.
        val updatedRecent = if (current is MobileRoute.Tab &&
            current.tab == MobileTopTab.SEARCH &&
            _uiState.value.searchQuery.trim().isNotEmpty()
        ) {
            prefsStore.addRecentSearch(activeIsolationProfileId(), _uiState.value.searchQuery.trim())
        } else {
            _uiState.value.recentSearches
        }
        _uiState.update {
            it.copy(
                route = MobileRoute.Detail(itemId),
                backStack = nextStack,
                activeSheet = null,
                recentSearches = updatedRecent,
            )
        }
        loadDetail(itemId)
    }

    fun openPerson(personId: String, personName: String) {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童借用模式不支持查看演职员全库作品")
            return
        }
        parentalGateGraceUntilMs = 0L
        if (_uiState.value.route is MobileRoute.Player) {
            exitPlayer()
        }
        dismissTransientToastIfNonActionable()
        val current = _uiState.value.route
        _uiState.update {
            it.copy(
                route = MobileRoute.Person(personId, personName),
                backStack = it.backStack + current,
                activeSheet = null,
                personName = personName,
                personLoading = true,
                personItems = emptyList(),
            )
        }
        val gen = personGen.incrementAndGet()
        scope.launch {
            runCatchingCancellable {
                repository.getPersonItems(personId, personName, limit = 36)
            }.onSuccess { items ->
                if (personGen.get() == gen) {
                    _uiState.update { it.copy(personLoading = false, personItems = items) }
                }
            }.onFailure { err ->
                if (personGen.get() == gen) {
                    _uiState.update { it.copy(personLoading = false) }
                    showToast(err.message ?: "加载演职员作品失败", isError = true)
                }
            }
        }
    }

    fun navigateBack(): Boolean {
        val st = _uiState.value
        if (st.parentalGate != null) {
            dismissParentalGate()
            return true
        }
        if (st.meteredPlaybackPauseNotice) {
            dismissMeteredNoticeAndExitPlayer()
            return true
        }
        if (st.activeSheet != null) {
            closeSheet()
            return true
        }
        if (st.route is MobileRoute.Player) {
            val hasPlayerError = st.playerError != null || playerEngine.state.value.errorMessage != null
            if (st.screenLocked && !hasPlayerError) {
                showToast("屏幕已锁定，请先点按解锁")
                return true
            }
            exitPlayer()
            return true
        }
        val stack = st.backStack
        if (stack.isNotEmpty()) {
            val prev = stack.last()
            _uiState.update { it.copy(route = prev, backStack = stack.dropLast(1)) }
            if (prev is MobileRoute.Detail) {
                loadDetail(prev.itemId)
            } else if (prev is MobileRoute.Tab && prev.tab == MobileTopTab.HOME && homeNeedsSilentRefresh) {
                homeNeedsSilentRefresh = false
                loadHome(silent = true)
            }
            return true
        }
        if (st.route is MobileRoute.Tab && (st.route as MobileRoute.Tab).tab != MobileTopTab.HOME) {
            selectTab(MobileTopTab.HOME)
            return true
        }
        return false
    }

    fun loadHome(silent: Boolean = false) {
        val server = _uiState.value.activeServer ?: return
        val gen = homeGen.incrementAndGet()
        scope.launch {
            if (!silent) {
                _uiState.update { it.copy(homeLoading = true, homeError = null) }
            }
            runCatchingCancellable {
                repository.getHomeData()
            }.onSuccess { rawData ->
                if (homeGen.get() != gen || _uiState.value.activeServer?.id != server.id) return@launch
                val stNow = _uiState.value
                val borrowingKids = stNow.kidsModeActive && stNow.kidsBorrowingPersonalServer
                val allowedLibIds = stNow.mobileSettings.kidsAllowedLibraryIds
                val data = if (borrowingKids) {
                    val allowedLibs = rawData.libraries.filter { it.id in allowedLibIds }
                    val knownLibIds = rawData.libraries.map { it.id }.toSet()
                    val allowedLibNames = allowedLibs.map { it.name }.toSet()
                    rawData.copy(
                        libraries = allowedLibs,
                        // Never expose Personal Space resume/favorites inside borrowed Kids Space.
                        resumeItems = emptyList(),
                        favoriteItems = emptyList(),
                        latestSections = rawData.latestSections.filter { sec ->
                            // Prefer exact section/library ID matching (eliminating same-name library spoofing);
                            // fall back to title match only if backend didn't key HomeSection.id by library id.
                            if (sec.id in knownLibIds) {
                                sec.id in allowedLibIds
                            } else {
                                val title = sec.title.trim()
                                allowedLibNames.any { libName ->
                                    val cleanLib = libName.trim()
                                    title.equals(cleanLib, ignoreCase = true) ||
                                        title.equals("最新$cleanLib", ignoreCase = true) ||
                                        title.equals("最新 $cleanLib", ignoreCase = true) ||
                                        title.equals("最近添加的$cleanLib", ignoreCase = true) ||
                                        title.equals("最近添加的 $cleanLib", ignoreCase = true) ||
                                        title.equals("Latest $cleanLib", ignoreCase = true)
                                }
                            }
                        }.map { sec ->
                            sec.copy(items = sec.items.map(::sanitizeCardForKidsBorrow))
                        },
                    )
                } else {
                    rawData
                }
                if ((!stNow.kidsModeActive || borrowingKids) && rawData.libraries.isNotEmpty()) {
                    val srvId = _uiState.value.activeServer?.id
                    if (!srvId.isNullOrBlank()) {
                        prefsStore.saveParentLibrariesSnapshot(srvId, rawData.libraries)
                    }
                }
                val firstLibId = _uiState.value.selectedLibraryId
                    ?.takeIf { id -> data.libraries.any { it.id == id } }
                    ?: data.libraries.firstOrNull()?.id
                _uiState.update {
                    it.copy(
                        homeLoading = false,
                        homeData = data,
                        homeError = null,
                        selectedLibraryId = firstLibId,
                        parentLibrariesForKids = if (!stNow.kidsModeActive || borrowingKids) {
                            rawData.libraries
                        } else {
                            it.parentLibrariesForKids
                        },
                    )
                }
            }.onFailure { err ->
                if (homeGen.get() != gen) return@launch
                _uiState.update {
                    it.copy(
                        homeLoading = false,
                        homeError = redactSensitiveText(err.message ?: "首页加载失败"),
                    )
                }
            }
        }
    }

    fun selectLibrary(libraryId: String) {
        val st = _uiState.value
        if (st.kidsModeActive && st.kidsBorrowingPersonalServer &&
            libraryId != ALL_LIBRARIES_SENTINEL &&
            st.mobileSettings.kidsAllowedLibraryIds.isNotEmpty() &&
            libraryId !in st.mobileSettings.kidsAllowedLibraryIds
        ) {
            return
        }
        _uiState.update {
            it.copy(
                selectedLibraryId = libraryId,
                libraryItems = emptyList(),
                libraryTotalCount = 0,
                librarySelectedGenre = null,
                libraryAvailableGenres = emptyList(),
                libraryError = null,
            )
        }
        loadLibraryItems(reset = true)
    }

    fun updateLibrarySort(sort: LibrarySortOption) {
        _uiState.update { cur ->
            val nextAscending = if (cur.librarySort == sort) !cur.librarySortAscending else sort.defaultAscending
            cur.copy(librarySort = sort, librarySortAscending = nextAscending)
        }
        loadLibraryItems(reset = true)
    }

    fun toggleLibraryUnplayed() {
        if (_uiState.value.kidsBorrowingPersonalServer) return
        _uiState.update { it.copy(libraryUnplayedOnly = !it.libraryUnplayedOnly) }
        loadLibraryItems(reset = true)
    }

    fun toggleLibraryFavorites() {
        if (_uiState.value.kidsBorrowingPersonalServer) return
        _uiState.update { it.copy(libraryFavoritesOnly = !it.libraryFavoritesOnly) }
        loadLibraryItems(reset = true)
    }

    fun resetLibraryFilters() {
        _uiState.update {
            it.copy(
                libraryUnplayedOnly = false,
                libraryFavoritesOnly = false,
                libraryMinYear = null,
                libraryMaxYear = null,
                librarySelectedGenre = null,
            )
        }
        loadLibraryItems(reset = true)
    }

    fun openLibraryFavorites() {
        // Use cross-library sentinel so tapping "我的收藏 · 全部 >" displays ALL favorited movies,
        // series, anime, and documentaries across every authorized library without dropping non-first libs!
        _uiState.update {
            it.copy(
                route = MobileRoute.Tab(MobileTopTab.LIBRARY),
                backStack = emptyList(),
                activeSheet = null,
                selectedLibraryId = ALL_LIBRARIES_SENTINEL,
                libraryFavoritesOnly = true,
                libraryUnplayedOnly = false,
                libraryMinYear = null,
                libraryMaxYear = null,
                librarySelectedGenre = null,
                libraryItems = emptyList(),
                libraryTotalCount = 0,
            )
        }
        loadLibraryItems(reset = true)
    }

    fun updateLibraryYearRange(minYear: Int?, maxYear: Int? = null) {
        _uiState.update { it.copy(libraryMinYear = minYear, libraryMaxYear = maxYear) }
        loadLibraryItems(reset = true)
    }

    fun updateLibraryMinYear(minYear: Int?) = updateLibraryYearRange(minYear, null)

    fun updateLibraryGenre(genre: String?) {
        _uiState.update { it.copy(librarySelectedGenre = genre) }
        loadLibraryItems(reset = true)
    }

    fun loadLibraryItems(reset: Boolean = false) {
        val st = _uiState.value
        val borrowingKids = st.kidsModeActive && st.kidsBorrowingPersonalServer
        val allowedIds = st.mobileSettings.kidsAllowedLibraryIds
        val libId = st.selectedLibraryId ?: st.homeData?.libraries?.firstOrNull()?.id ?: return
        if (borrowingKids && libId != ALL_LIBRARIES_SENTINEL && allowedIds.isNotEmpty() && libId !in allowedIds) {
            _uiState.update { it.copy(libraryLoading = false, libraryItems = emptyList(), libraryTotalCount = 0) }
            return
        }

        val startIndex = if (reset) 0 else st.libraryItems.size
        if (libId != ALL_LIBRARIES_SENTINEL && !reset && st.libraryTotalCount > 0 && st.libraryItems.size >= st.libraryTotalCount) {
            return
        }

        val gen = libraryGen.incrementAndGet()
        scope.launch {
            _uiState.update { it.copy(libraryLoading = true, libraryError = null) }
            val filterList = buildList {
                if (!borrowingKids && st.libraryUnplayedOnly) add("IsUnplayed")
                if (!borrowingKids && st.libraryFavoritesOnly) add("IsFavorite")
            }.joinToString(",").takeIf { it.isNotEmpty() }

            if (libId == ALL_LIBRARIES_SENTINEL) {
                val targetLibs = st.homeData?.libraries.orEmpty().let { libs ->
                    if (borrowingKids && allowedIds.isNotEmpty()) libs.filter { it.id in allowedIds } else libs
                }
                if (reset) {
                    allLibsCursorOffsets.clear()
                    allLibsTotalCounts.clear()
                    allLibsExhausted.clear()
                }
                val activeLibsToFetch = targetLibs.filter { it.id !in allLibsExhausted }
                if (!reset && activeLibsToFetch.isEmpty()) {
                    _uiState.update { it.copy(libraryLoading = false) }
                    return@launch
                }
                val pageSizePerLib = if (targetLibs.size <= 3) 40 else 24
                runCatchingCancellable {
                    val perLibBatches = mutableListOf<List<MediaCard>>()
                    if (reset && st.libraryFavoritesOnly && !st.libraryUnplayedOnly &&
                        st.libraryMinYear == null && st.libraryMaxYear == null && st.librarySelectedGenre == null
                    ) {
                        st.homeData?.favoriteItems?.takeIf { it.isNotEmpty() }?.let { perLibBatches.add(it) }
                    }
                    val nextOffsets = LinkedHashMap(allLibsCursorOffsets)
                    val nextTotals = LinkedHashMap(allLibsTotalCounts)
                    val nextExhausted = HashSet(allLibsExhausted)
                    // Fetch active libraries concurrently to avoid N * RTT serial latency and keep real errors.
                    val results = coroutineScope {
                        activeLibsToFetch.map { lib ->
                            val curOffset = nextOffsets[lib.id] ?: 0
                            async {
                                lib to runCatchingCancellable {
                                    repository.getLibraryItems(
                                        LibraryQuery(
                                            parentId = lib.id,
                                            startIndex = curOffset,
                                            limit = pageSizePerLib,
                                            sortBy = st.librarySort.sortBy,
                                            sortOrder = if (st.librarySortAscending) "Ascending" else "Descending",
                                            filters = filterList,
                                            minYear = st.libraryMinYear,
                                            maxYear = st.libraryMaxYear,
                                            genre = st.librarySelectedGenre,
                                        ),
                                    )
                                }
                            }
                        }.awaitAll()
                    }
                    var succeededCount = 0
                    var firstFailure: Throwable? = null
                    results.forEach { (lib, res) ->
                        val curOffset = nextOffsets[lib.id] ?: 0
                        res.onSuccess { page ->
                            succeededCount += 1
                            if (page.items.isNotEmpty()) {
                                perLibBatches.add(page.items)
                            }
                            val advanced = curOffset + page.items.size
                            nextOffsets[lib.id] = advanced
                            nextTotals[lib.id] = page.totalCount.coerceAtLeast(advanced)
                            if (page.items.isEmpty() || advanced >= page.totalCount) {
                                nextExhausted += lib.id
                            }
                        }.onFailure { err ->
                            // NEVER mark a transient failed library as exhausted!
                            if (firstFailure == null) firstFailure = err
                        }
                    }
                    if (succeededCount == 0 && firstFailure != null) {
                        throw firstFailure!!
                    }
                    val fetchedBatch = interleaveLibraryBatches(perLibBatches)
                    Triple(fetchedBatch, Triple(nextOffsets, nextTotals, nextExhausted), targetLibs)
                }.onSuccess { (batch, cursors, libs) ->
                    if (libraryGen.get() != gen) return@launch
                    allLibsCursorOffsets = cursors.first
                    allLibsTotalCounts = cursors.second
                    allLibsExhausted = cursors.third
                    val sanitizedBatch = if (borrowingKids) batch.map(::sanitizeCardForKidsBorrow) else batch
                    val sortedNewBatch = sortMergedLibraryItems(
                        items = sanitizedBatch.distinctBy { it.id },
                        sort = st.librarySort,
                        ascending = st.librarySortAscending,
                    )
                    // Append sorted new page strictly AFTER already-viewed items so scrolling to
                    // load more NEVER jumps or shuffles posters currently on screen.
                    val merged = if (reset) {
                        sortedNewBatch
                    } else {
                        (st.libraryItems + sortedNewBatch).distinctBy { it.id }
                    }
                    val estimatedTotal = libs.sumOf { allLibsTotalCounts[it.id] ?: 0 }
                        .coerceAtLeast(merged.size)
                    val hasMore = libs.any { it.id !in allLibsExhausted }
                    val effectiveTotal = if (hasMore) maxOf(estimatedTotal, merged.size + 1) else merged.size
                    val genres = if (st.librarySelectedGenre == null) {
                        extractAvailableGenres(merged, fallback = st.libraryAvailableGenres)
                    } else {
                        st.libraryAvailableGenres
                    }
                    _uiState.update {
                        it.copy(
                            libraryLoading = false,
                            libraryItems = merged,
                            libraryTotalCount = effectiveTotal,
                            libraryAvailableGenres = genres,
                            libraryError = null,
                        )
                    }
                }.onFailure { err ->
                    if (libraryGen.get() != gen) return@launch
                    _uiState.update {
                        it.copy(
                            libraryLoading = false,
                            libraryError = redactSensitiveText(err.message ?: "片库加载失败"),
                        )
                    }
                }
                return@launch
            }

            runCatchingCancellable {
                repository.getLibraryItems(
                    LibraryQuery(
                        parentId = libId,
                        startIndex = startIndex,
                        limit = 40,
                        sortBy = st.librarySort.sortBy,
                        sortOrder = if (st.librarySortAscending) "Ascending" else "Descending",
                        filters = filterList,
                        minYear = st.libraryMinYear,
                        maxYear = st.libraryMaxYear,
                        genre = st.librarySelectedGenre,
                    ),
                )
            }.onSuccess { paged ->
                if (libraryGen.get() != gen) return@launch
                val items = if (borrowingKids) paged.items.map(::sanitizeCardForKidsBorrow) else paged.items
                val merged = if (reset) items else (st.libraryItems + items).distinctBy { it.id }
                val genres = if (st.librarySelectedGenre == null) {
                    extractAvailableGenres(merged, fallback = st.libraryAvailableGenres)
                } else {
                    st.libraryAvailableGenres
                }
                _uiState.update {
                    it.copy(
                        libraryLoading = false,
                        libraryItems = merged,
                        libraryTotalCount = paged.totalCount,
                        libraryAvailableGenres = genres,
                        libraryError = null,
                    )
                }
            }.onFailure { err ->
                if (libraryGen.get() != gen) return@launch
                _uiState.update {
                    it.copy(
                        libraryLoading = false,
                        libraryError = redactSensitiveText(err.message ?: "片库加载失败"),
                    )
                }
            }
        }
    }

    fun updateSearchQuery(raw: String, immediate: Boolean = false) {
        _uiState.update { it.copy(searchQuery = raw, searchError = null) }
        searchDebounceJob?.cancel()
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            searchGen.incrementAndGet()
            _uiState.update { it.copy(searchLoading = false, searchResults = emptyList()) }
            return
        }
        val gen = searchGen.incrementAndGet()
        searchDebounceJob = scope.launch {
            if (!immediate) delay(280L)
            _uiState.update { it.copy(searchLoading = true) }
            runCatchingCancellable {
                val stNow = _uiState.value
                if (stNow.kidsModeActive && stNow.kidsBorrowingPersonalServer) {
                    // Strictly scope borrowed Kids Space search inside parent-authorized libraries
                    // using Rust server-side ParentId search (1 request/library on Emby/Jellyfin,
                    // works on arbitrarily large libraries without 480-item truncation).
                    val allowedLibs = stNow.mobileSettings.kidsAllowedLibraryIds.toList()
                    val scoped = mutableListOf<MediaCard>()
                    for (libId in allowedLibs) {
                        val hits = runCatchingCancellable {
                            repository.searchItemsInLibrary(
                                keyword = trimmed,
                                parentId = libId,
                                limit = 30,
                            )
                        }.getOrDefault(emptyList())
                        scoped += hits
                        if (scoped.size >= 36) break
                    }
                    scoped.distinctBy { it.id }.take(36).map(::sanitizeCardForKidsBorrow)
                } else {
                    repository.searchItems(trimmed, limit = 36)
                }
            }.onSuccess { list ->
                if (searchGen.get() != gen) return@launch
                val updatedRecent = if (immediate && list.isNotEmpty()) {
                    prefsStore.addRecentSearch(activeIsolationProfileId(), trimmed)
                } else {
                    _uiState.value.recentSearches
                }
                _uiState.update {
                    it.copy(
                        searchLoading = false,
                        searchResults = list,
                        recentSearches = updatedRecent,
                    )
                }
            }.onFailure { err ->
                if (searchGen.get() != gen) return@launch
                _uiState.update {
                    it.copy(
                        searchLoading = false,
                        searchError = redactSensitiveText(err.message ?: "搜索失败"),
                    )
                }
            }
        }
    }

    fun commitSearchTerm(term: String) {
        val clean = term.trim()
        if (clean.isEmpty()) return
        val updated = prefsStore.addRecentSearch(activeIsolationProfileId(), clean)
        _uiState.update { it.copy(recentSearches = updated) }
        updateSearchQuery(clean, immediate = true)
    }

    fun clearRecentSearches() {
        prefsStore.clearRecentSearches(activeIsolationProfileId())
        _uiState.update { it.copy(recentSearches = emptyList()) }
    }

    private data class ResolvedSeriesTarget(
        val seasonId: String?,
        val episodes: List<EpisodeItem>,
        val targetEpisode: EpisodeItem?,
    )

    private fun buildSeriesOfflineResumeMap(
        seriesId: String,
        episodes: List<EpisodeItem>,
    ): Map<String, Long> {
        val serverId = _uiState.value.activeServer?.id.orEmpty()
        if (seriesId.isBlank() || serverId.isBlank() || episodes.isEmpty()) return emptyMap()
        val profileId = activeIsolationProfileId()
        val records = offlineManager.records.value
        return episodes.associate { ep ->
            val key = io.github.luissuarez.frama.domain.offlineIsolationKey(
                profileId = profileId,
                serverId = serverId,
                itemId = seriesId,
                episodeId = ep.id,
            )
            ep.id to resolveEffectiveEpisodeResumeMs(0L, records[key])
        }
    }

    private suspend fun resolveBestSeriesTarget(
        seriesId: String,
        seasons: List<SeasonInfo>,
        preferredSeasonId: String? = null,
        borrowingKids: Boolean = false,
    ): ResolvedSeriesTarget {
        if (seasons.isEmpty()) return ResolvedSeriesTarget(null, emptyList(), null)
        fun normalizeForMode(raw: List<EpisodeItem>): List<EpisodeItem> =
            if (borrowingKids) raw.map(::sanitizeEpisodeForKidsBorrow) else raw

        if (!preferredSeasonId.isNullOrBlank() && seasons.any { it.id == preferredSeasonId }) {
            val eps = normalizeForMode(
                runCatchingCancellable { repository.getEpisodes(seriesId, preferredSeasonId) }
                    .getOrDefault(emptyList()),
            )
            val offlineMap = buildSeriesOfflineResumeMap(seriesId, eps)
            return ResolvedSeriesTarget(preferredSeasonId, eps, pickBestEpisodeFromList(eps, offlineMap))
        }
        val ordered = orderSeasonsForResume(seasons)
        var firstFallback: ResolvedSeriesTarget? = null
        var firstUnplayed: ResolvedSeriesTarget? = null
        for (season in ordered.take(12)) {
            val eps = normalizeForMode(
                runCatchingCancellable { repository.getEpisodes(seriesId, season.id) }
                    .getOrDefault(emptyList()),
            )
            if (eps.isEmpty()) continue
            val offlineMap = buildSeriesOfflineResumeMap(seriesId, eps)
            fun effResume(ep: EpisodeItem): Long =
                maxOf(ep.resumePositionMs.coerceAtLeast(0L), (offlineMap[ep.id] ?: 0L).coerceAtLeast(0L))

            fun effPct(ep: EpisodeItem): Double {
                val cloudPct = ep.playedPercentage?.coerceIn(0.0, 100.0)
                val dur = ep.durationMs
                val er = effResume(ep)
                val resumePct = if (dur != null && dur > 0L && er > 0L) {
                    (er.toDouble() / dur.toDouble() * 100.0).coerceIn(0.0, 100.0)
                } else {
                    null
                }
                return maxOf(cloudPct ?: 0.0, resumePct ?: 0.0)
            }
            if (firstFallback == null) {
                firstFallback = ResolvedSeriesTarget(
                    season.id,
                    eps,
                    pickBestEpisodeFromList(eps, offlineMap) ?: eps.firstOrNull(),
                )
            }
            val inProgress = eps.firstOrNull { effResume(it) > 5_000L && effPct(it) < 95.0 }
            if (inProgress != null) {
                return ResolvedSeriesTarget(season.id, eps, inProgress)
            }
            if (firstUnplayed == null) {
                val unplayed = eps.firstOrNull { effPct(it) < 95.0 }
                if (unplayed != null) {
                    firstUnplayed = ResolvedSeriesTarget(season.id, eps, unplayed)
                }
            }
        }
        return firstUnplayed
            ?: firstFallback
            ?: ResolvedSeriesTarget(ordered.first().id, emptyList(), null)
    }

    fun loadDetail(itemId: String) {
        val gen = detailGen.incrementAndGet()
        seasonGen.incrementAndGet()
        scope.launch {
            _uiState.update {
                it.copy(
                    detailLoading = true,
                    detailError = null,
                    detailPrimaryEpisodeId = null,
                    detailPrimaryEpisodeSources = emptyList(),
                    detailPrimaryEpisodePreferredSourceId = null,
                    detailSeasons = emptyList(),
                    selectedSeasonId = null,
                    detailEpisodes = emptyList(),
                )
            }
            runCatchingCancellable {
                val borrowingKidsAtLoad = _uiState.value.kidsModeActive && _uiState.value.kidsBorrowingPersonalServer
                val item = repository.getItemDetail(itemId)
                val seriesId = if (item.itemType.equals("Series", ignoreCase = true)) {
                    item.id
                } else {
                    item.seriesId
                }
                val seasons = if (!seriesId.isNullOrBlank()) {
                    runCatchingCancellable { repository.getSeasons(seriesId) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                val resolved = if (!seriesId.isNullOrBlank() && seasons.isNotEmpty()) {
                    resolveBestSeriesTarget(
                        seriesId = seriesId,
                        seasons = seasons,
                        preferredSeasonId = item.seasonId,
                        borrowingKids = borrowingKidsAtLoad,
                    )
                } else {
                    null
                }
                // On-demand single-episode spec lookup for Series detail so users can inspect video/audio
                // specs and remembered multi-version preference BEFORE pressing Play (1 request, zero bulk scan).
                val primaryEpSpec: Pair<List<MediaSourceSummary>, String?> =
                    if (item.itemType.equals("Series", ignoreCase = true) &&
                        item.mediaSources.isEmpty() &&
                        resolved?.targetEpisode != null
                    ) {
                        runCatchingCancellable {
                            val epDet = repository.getItemDetail(resolved.targetEpisode.id)
                            epDet.mediaSources to epDet.preferredMediaSourceId
                        }.getOrDefault(emptyList<MediaSourceSummary>() to null)
                    } else {
                        emptyList<MediaSourceSummary>() to null
                    }
                Pair(Triple(item, seasons, resolved), primaryEpSpec)
            }.onSuccess { (triple, primaryEpSpec) ->
                val (rawItem, seasons, resolved) = triple
                val (primaryEpSources, primaryEpPreferredSourceId) = primaryEpSpec
                if (detailGen.get() != gen) return@launch
                val borrowingKids = _uiState.value.kidsModeActive && _uiState.value.kidsBorrowingPersonalServer
                val item = if (borrowingKids) sanitizeDetailForKidsBorrow(rawItem) else rawItem
                val orderedSeasons = orderSeasonsForResume(seasons)
                val initialSeasonId = resolved?.seasonId ?: orderedSeasons.firstOrNull()?.id
                val initialEpisodes = resolved?.episodes.orEmpty().let { eps ->
                    if (borrowingKids) eps.map(::sanitizeEpisodeForKidsBorrow) else eps
                }
                // Sync lightweight remembered edition hints & cloud-completed baselines for offline caches
                // so Home/Continue Watching taps honor remembered 4K editions and offline rewatches of
                // already-watched titles never get wiped on reconnect.
                val srvIdNow = _uiState.value.activeServer?.id
                if (!borrowingKids && !srvIdNow.isNullOrBlank()) {
                    val isoProfile = activeIsolationProfileId()
                    val prefSrcId = item.preferredMediaSourceId ?: primaryEpPreferredSourceId
                    val prefSources = item.mediaSources.ifEmpty { primaryEpSources }
                    val prefSrc = prefSrcId?.let { pid -> prefSources.firstOrNull { it.id == pid } }
                    if (prefSrc != null) {
                        val targetItemForHint = if (item.itemType.equals("Series", ignoreCase = true)) {
                            resolved?.targetEpisode?.id ?: item.id
                        } else {
                            item.id
                        }
                        val seriesIdForHint = if (item.itemType.equals("Series", ignoreCase = true)) item.id else item.seriesId
                        prefsStore.saveRememberedEditionHint(
                            profileId = isoProfile,
                            serverId = srvIdNow,
                            itemId = targetItemForHint,
                            seriesId = seriesIdForHint,
                            mediaSourceId = prefSrc.id,
                            mediaSourceName = prefSrc.name,
                            mediaSourceBadge = prefSrc.videoBadge,
                        )
                    }
                    if (!item.itemType.equals("Series", ignoreCase = true)) {
                        val isEpItem = item.itemType.equals("Episode", ignoreCase = true) && !item.seriesId.isNullOrBlank()
                        val rec = offlineManager.findRecord(
                            profileId = isoProfile,
                            serverId = srvIdNow,
                            itemId = if (isEpItem) item.seriesId!! else item.id,
                            episodeId = if (isEpItem) item.id else null,
                        )
                        if (rec != null) {
                            if (item.isPlayed && rec.lastPositionMs == 0L && !rec.cloudCompletedBaseline) {
                                offlineManager.updateCloudCompletedBaseline(rec.key, true)
                            } else if (!item.isPlayed && rec.cloudCompletedBaseline) {
                                offlineManager.updateCloudCompletedBaseline(rec.key, false)
                            }
                        }
                    } else {
                        initialEpisodes.forEach { ep ->
                            val epPlayed = (ep.playedPercentage ?: 0.0) >= 95.0
                            val rec = offlineManager.findRecord(isoProfile, srvIdNow, item.id, ep.id)
                            if (rec != null) {
                                if (epPlayed && rec.lastPositionMs == 0L && !rec.cloudCompletedBaseline) {
                                    offlineManager.updateCloudCompletedBaseline(rec.key, true)
                                } else if (!epPlayed && rec.cloudCompletedBaseline) {
                                    offlineManager.updateCloudCompletedBaseline(rec.key, false)
                                }
                            }
                        }
                    }
                }
                _uiState.update {
                    it.copy(
                        detailLoading = false,
                        detail = item,
                        detailPrimaryEpisodeId = when {
                            item.itemType.equals("Series", ignoreCase = true) -> resolved?.targetEpisode?.id
                            item.itemType.equals("Episode", ignoreCase = true) -> item.id
                            else -> null
                        },
                        detailPrimaryEpisodeSources = primaryEpSources,
                        detailPrimaryEpisodePreferredSourceId = primaryEpPreferredSourceId,
                        detailSeasons = orderedSeasons,
                        selectedSeasonId = initialSeasonId,
                        detailEpisodes = initialEpisodes,
                        detailEpisodesLoading = false,
                        detailEpisodesError = null,
                    )
                }
            }.onFailure { err ->
                if (detailGen.get() != gen) return@launch
                _uiState.update {
                    it.copy(
                        detailLoading = false,
                        detailError = redactSensitiveText(err.message ?: "详情加载失败"),
                    )
                }
            }
        }
    }

    fun selectDetailSeason(seriesId: String, seasonId: String) {
        val gen = seasonGen.incrementAndGet()
        val borrowingKids = _uiState.value.kidsModeActive && _uiState.value.kidsBorrowingPersonalServer
        _uiState.update {
            it.copy(
                selectedSeasonId = seasonId,
                // Immediately clear prior season's episode media sources so a cross-season switch
                // can NEVER pass Season 1's mediaSourceId into Season 2 playback or offline cache.
                detailPrimaryEpisodeId = null,
                detailPrimaryEpisodeSources = emptyList(),
                detailPrimaryEpisodePreferredSourceId = null,
                detailEpisodes = emptyList(),
                detailEpisodesLoading = true,
                detailEpisodesError = null,
            )
        }
        scope.launch {
            runCatchingCancellable {
                val rawEps = repository.getEpisodes(seriesId, seasonId)
                val eps = if (borrowingKids) rawEps.map(::sanitizeEpisodeForKidsBorrow) else rawEps
                val primaryEp = pickBestEpisodeFromList(eps, buildSeriesOfflineResumeMap(seriesId, eps))
                val primarySpec: Pair<List<MediaSourceSummary>, String?> = if (primaryEp != null) {
                    runCatchingCancellable {
                        val epDet = repository.getItemDetail(primaryEp.id)
                        epDet.mediaSources to epDet.preferredMediaSourceId
                    }.getOrDefault(emptyList<MediaSourceSummary>() to null)
                } else {
                    emptyList<MediaSourceSummary>() to null
                }
                Triple(eps, primaryEp?.id, primarySpec)
            }.onSuccess { (eps, primaryEpId, primarySpec) ->
                val (primarySources, primaryPreferredId) = primarySpec
                if (seasonGen.get() == gen) {
                    _uiState.update {
                        it.copy(
                            detailEpisodesLoading = false,
                            detailEpisodes = eps,
                            detailPrimaryEpisodeId = primaryEpId,
                            detailPrimaryEpisodeSources = primarySources,
                            detailPrimaryEpisodePreferredSourceId = primaryPreferredId,
                            detailEpisodesError = null,
                        )
                    }
                }
            }.onFailure { err ->
                if (seasonGen.get() == gen) {
                    _uiState.update {
                        it.copy(
                            detailEpisodesLoading = false,
                            detailEpisodesError = redactSensitiveText(err.message ?: "分集加载失败"),
                        )
                    }
                }
            }
        }
    }

    fun toggleDetailFavorite() {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童借用模式为只读隔离，不支持修改收藏状态")
            return
        }
        val det = _uiState.value.detail ?: return
        val startProfileGen = profileGen.get()
        val startDetailGen = detailGen.get()
        val targetId = if (det.itemType.equals("Episode", ignoreCase = true) && !det.seriesId.isNullOrBlank()) {
            det.seriesId!!
        } else {
            det.id
        }
        val next = !det.isFavorite
        _uiState.update { st ->
            st.copy(
                detail = det.copy(isFavorite = next),
                homeData = st.homeData?.let { home ->
                    val nextFavs = if (next) {
                        if (home.favoriteItems.any { it.id == targetId }) {
                            home.favoriteItems
                        } else {
                            listOf(
                                MediaCard(
                                    id = targetId,
                                    title = det.title,
                                    itemType = det.itemType,
                                    year = det.year,
                                    rating = det.rating,
                                    posterUrl = det.posterUrl,
                                    backdropUrl = det.backdropUrl,
                                    subtitle = det.genres.firstOrNull(),
                                    durationMs = det.durationMs,
                                    resumePositionMs = det.resumePositionMs,
                                    playedPercentage = det.playedPercentage,
                                ),
                            ) + home.favoriteItems
                        }
                    } else {
                        home.favoriteItems.filterNot { it.id == targetId }
                    }
                    home.copy(favoriteItems = nextFavs)
                },
            )
        }
        scope.launch {
            runCatchingCancellable {
                repository.setItemFavorite(targetId, next)
            }.onSuccess {
                if (profileGen.get() != startProfileGen) return@launch
                homeNeedsSilentRefresh = true
                showToast(if (next) "已加入收藏" else "已取消收藏")
            }.onFailure { err ->
                if (profileGen.get() == startProfileGen && detailGen.get() == startDetailGen) {
                    _uiState.update { it.copy(detail = det) }
                    showToast(err.message ?: "收藏操作失败", isError = true)
                }
            }
        }
    }

    /**
     * Toggle played status while preserving original playback progress (and per-episode snapshots
     * for Series) so undoing "Mark Watched" cleanly restores exact prior timestamps and watched flags.
     */
    fun toggleDetailPlayed() {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童借用模式为只读隔离，不支持修改观看状态")
            return
        }
        val det = _uiState.value.detail ?: return
        val serverId = _uiState.value.activeServer?.id ?: return
        val profileId = _uiState.value.activeProfile.id
        val startProfileGen = profileGen.get()
        val startDetailGen = detailGen.get()
        val nextPlayed = !det.isPlayed
        val isSeries = det.itemType.equals("Series", ignoreCase = true)
        val snapshotKey = "$profileId::$serverId::${det.id}"
        val priorEpisodes = _uiState.value.detailEpisodes
        val allSeasons = _uiState.value.detailSeasons
        val selectedSeasonId = _uiState.value.selectedSeasonId
        var seriesSnapshotsToRestore: List<EpisodePlayedSnapshot>? = null
        var capturedOfflineSeriesResumeByEp: Map<String, Long> = emptyMap()
        var restoredMovieResumeMs = 0L
        var restoredMoviePlayedPct = 0.0
        val isEpDet = !isSeries && det.itemType.equals("Episode", ignoreCase = true) && !det.seriesId.isNullOrBlank()
        val capturedDetailOfflinePrevMs: Long = if (!isSeries) {
            offlineManager.findRecord(
                profileId = profileId,
                serverId = serverId,
                itemId = if (isEpDet) det.seriesId!! else det.id,
                episodeId = if (isEpDet) det.id else null,
            )?.lastPositionMs?.coerceAtLeast(0L) ?: 0L
        } else {
            0L
        }

        if (nextPlayed) {
            // If this item/series is currently loaded in the player (e.g. companion panel or
            // background audio listening), pause and silence future STOPPED/progress reports so
            // exiting the player or a 12s heartbeat NEVER overwrites the manual "Watched" status.
            val liveSt = _uiState.value
            val activePlan = liveSt.activePlan
            val activeOffline = liveSt.playingOfflineRecord
            val matchesActiveOnline = activeOffline == null && activePlan != null &&
                (activePlan.itemId == det.id || (isSeries && activePlan.seriesId == det.id))
            val matchesActiveOffline = activeOffline != null &&
                (activeOffline.itemId == det.id || activeOffline.episodeId == det.id)
            if (matchesActiveOnline || matchesActiveOffline) {
                progressReportJob?.cancel()
                progressReportJob = null
                playerEngine.pause()
                if (matchesActiveOnline) {
                    sessionController.abandonSessionAfterManualPlayed(releaseEngine = false)
                }
                if (matchesActiveOffline) {
                    suppressedOfflineProgressRecordKey = activeOffline?.key
                }
            }
            val effectivePrevResumeMs = maxOf(
                det.resumePositionMs.coerceAtLeast(0L),
                capturedDetailOfflinePrevMs,
            )
            prefsStore.saveWatchedRestoreSnapshot(
                profileId = profileId,
                serverId = serverId,
                snapshot = WatchedRestoreSnapshot(
                    itemId = det.id,
                    previousResumeMs = effectivePrevResumeMs,
                    previousPlayedPercentage = det.playedPercentage,
                ),
            )
            if (isSeries) {
                val offlineSeriesRecs = offlineManager.recordsForProfile(profileId)
                    .filter { it.serverId == serverId && it.itemId == det.id && !it.episodeId.isNullOrBlank() }
                val offlineResumeByEp = offlineSeriesRecs.associate { it.episodeId!! to it.lastPositionMs }
                capturedOfflineSeriesResumeByEp = offlineResumeByEp
                if (priorEpisodes.isNotEmpty()) {
                    val snaps = priorEpisodes.map { ep ->
                        val mergedPos = maxOf(ep.resumePositionMs.coerceAtLeast(0L), offlineResumeByEp[ep.id] ?: 0L)
                        EpisodePlayedSnapshot(
                            episodeId = ep.id,
                            played = (ep.playedPercentage ?: 0.0) >= 95.0,
                            resumePositionMs = mergedPos,
                            playedPercentage = ep.playedPercentage,
                            durationMs = ep.durationMs,
                        )
                    }
                    lastSeriesPlayedSnapshots = lastSeriesPlayedSnapshots + (snapshotKey to snaps)
                    prefsStore.saveSeriesWatchedRestoreSnapshots(profileId, serverId, det.id, encodeEpisodeSnapshots(snaps))
                }
                // Zero out local offline bookmarks across the whole series so replaying a watched
                // cached episode starts cleanly from 00:00 (and Undo / failure rollback restores exact timestamps).
                offlineSeriesRecs.forEach { rec ->
                    offlineManager.resetPlaybackProgressForUnplayed(
                        profileId = profileId,
                        serverId = serverId,
                        itemId = det.id,
                        episodeId = rec.episodeId,
                        targetPositionMs = 0L,
                        cloudCompletedBaseline = true,
                    )
                }
            } else {
                offlineManager.resetPlaybackProgressForUnplayed(
                    profileId = profileId,
                    serverId = serverId,
                    itemId = if (isEpDet) det.seriesId!! else det.id,
                    episodeId = if (isEpDet) det.id else null,
                    targetPositionMs = 0L,
                    cloudCompletedBaseline = true,
                )
            }
            _uiState.update {
                it.copy(
                    detail = det.copy(
                        isPlayed = true,
                        resumePositionMs = 0L,
                        playedPercentage = 100.0,
                    ),
                    detailEpisodes = if (isSeries) {
                        it.detailEpisodes.map { ep -> ep.copy(playedPercentage = 100.0, resumePositionMs = 0L) }
                    } else {
                        it.detailEpisodes
                    },
                )
            }
        } else {
            suppressedOfflineProgressRecordKey = null
            // Read-only peek BEFORE network call so weak-network failures NEVER destroy restore snapshots!
            val restored = prefsStore.peekWatchedRestoreSnapshot(profileId, serverId, det.id)
            restoredMovieResumeMs = restored?.previousResumeMs ?: 0L
            restoredMoviePlayedPct = restored?.previousPlayedPercentage ?: 0.0
            seriesSnapshotsToRestore = lastSeriesPlayedSnapshots[snapshotKey]
                ?: prefsStore.peekSeriesWatchedRestoreSnapshots(profileId, serverId, det.id)
                    ?.let(::decodeEpisodeSnapshots)
            val optimisticSnaps = seriesSnapshotsToRestore?.associateBy { it.episodeId }.orEmpty()
            if (isSeries) {
                capturedOfflineSeriesResumeByEp = offlineManager.recordsForProfile(profileId)
                    .filter { it.serverId == serverId && it.itemId == det.id && !it.episodeId.isNullOrBlank() }
                    .associate { it.episodeId!! to it.lastPositionMs }
                val restoreIds = buildSet {
                    priorEpisodes.forEach { add(it.id) }
                    optimisticSnaps.keys.forEach { add(it) }
                }
                restoreIds.forEach { epId ->
                    val targetPos = optimisticSnaps[epId]?.resumePositionMs ?: 0L
                    offlineManager.resetPlaybackProgressForUnplayed(
                        profileId = profileId,
                        serverId = serverId,
                        itemId = det.id,
                        episodeId = epId,
                        targetPositionMs = targetPos,
                        cloudCompletedBaseline = optimisticSnaps[epId]?.played ?: false,
                    )
                }
            } else {
                offlineManager.resetPlaybackProgressForUnplayed(
                    profileId = profileId,
                    serverId = serverId,
                    itemId = if (isEpDet) det.seriesId!! else det.id,
                    episodeId = if (isEpDet) det.id else null,
                    targetPositionMs = restored?.previousResumeMs ?: 0L,
                    cloudCompletedBaseline = false,
                )
            }
            _uiState.update {
                it.copy(
                    detail = det.copy(
                        isPlayed = false,
                        resumePositionMs = restored?.previousResumeMs ?: 0L,
                        playedPercentage = restored?.previousPlayedPercentage ?: 0.0,
                    ),
                    detailEpisodes = if (isSeries) {
                        it.detailEpisodes.map { ep ->
                            val snap = optimisticSnaps[ep.id]
                            if (snap != null) {
                                ep.copy(
                                    playedPercentage = snap.playedPercentage,
                                    resumePositionMs = snap.resumePositionMs,
                                )
                            } else {
                                ep.copy(playedPercentage = 0.0)
                            }
                        }
                    } else {
                        it.detailEpisodes
                    },
                )
            }
        }

        scope.launch {
            runCatchingCancellable {
                // Before marking a multi-season Series as watched on Emby/Jellyfin, snapshot ALL
                // other seasons too so clicking Undo restores every season's watched/resume state.
                if (nextPlayed && isSeries && allSeasons.size > 1) {
                    val mergedById = linkedMapOf<String, EpisodePlayedSnapshot>()
                    priorEpisodes.forEach { ep ->
                        val mergedPos = maxOf(
                            ep.resumePositionMs.coerceAtLeast(0L),
                            capturedOfflineSeriesResumeByEp[ep.id] ?: 0L,
                        )
                        mergedById[ep.id] = EpisodePlayedSnapshot(
                            episodeId = ep.id,
                            played = (ep.playedPercentage ?: 0.0) >= 95.0,
                            resumePositionMs = mergedPos,
                            playedPercentage = ep.playedPercentage,
                            durationMs = ep.durationMs,
                        )
                    }
                    allSeasons.filter { it.id != selectedSeasonId }.forEach { otherSeason ->
                        val eps = runCatchingCancellable {
                            repository.getEpisodes(det.id, otherSeason.id)
                        }.getOrDefault(emptyList())
                        eps.forEach { ep ->
                            val mergedPos = maxOf(
                                ep.resumePositionMs.coerceAtLeast(0L),
                                capturedOfflineSeriesResumeByEp[ep.id] ?: 0L,
                            )
                            mergedById.putIfAbsent(
                                ep.id,
                                EpisodePlayedSnapshot(
                                    episodeId = ep.id,
                                    played = (ep.playedPercentage ?: 0.0) >= 95.0,
                                    resumePositionMs = mergedPos,
                                    playedPercentage = ep.playedPercentage,
                                    durationMs = ep.durationMs,
                                ),
                            )
                        }
                    }
                    // Backstop any cached episode belonging to a season whose network fetch timed out
                    // so its cleared local bookmark is STILL preserved in the undo snapshot.
                    capturedOfflineSeriesResumeByEp.forEach { (epId, offlinePos) ->
                        if (offlinePos > 0L) {
                            mergedById.putIfAbsent(
                                epId,
                                EpisodePlayedSnapshot(
                                    episodeId = epId,
                                    played = false,
                                    resumePositionMs = offlinePos,
                                    playedPercentage = null,
                                    durationMs = null,
                                ),
                            )
                        }
                    }
                    if (mergedById.isNotEmpty()) {
                        val allSnaps = mergedById.values.toList()
                        lastSeriesPlayedSnapshots = lastSeriesPlayedSnapshots + (snapshotKey to allSnaps)
                        prefsStore.saveSeriesWatchedRestoreSnapshots(
                            profileId = profileId,
                            serverId = serverId,
                            seriesId = det.id,
                            snapshotsJson = encodeEpisodeSnapshots(allSnaps),
                        )
                    }
                }
                repository.setItemPlayed(det.id, nextPlayed)
                var episodeRestoreFailures = 0
                if (!nextPlayed) {
                    var queuedProgressRestore = false
                    if (isSeries && !seriesSnapshotsToRestore.isNullOrEmpty()) {
                        seriesSnapshotsToRestore.forEach { snap ->
                            if (snap.played) {
                                runCatchingCancellable { repository.setItemPlayed(snap.episodeId, true) }
                                    .onFailure { episodeRestoreFailures += 1 }
                            } else if (snap.resumePositionMs > 0L) {
                                val resolvedSrcId = runCatchingCancellable {
                                    val epDet = repository.getItemDetail(snap.episodeId)
                                    epDet.preferredMediaSourceId ?: epDet.mediaSources.firstOrNull()?.id
                                }.getOrNull() ?: snap.episodeId
                                runCatchingCancellable {
                                    repository.recordOfflineCachedPlaybackProgress(
                                        serverId = serverId,
                                        itemId = snap.episodeId,
                                        mediaSourceId = resolvedSrcId,
                                        positionMs = snap.resumePositionMs,
                                        durationMs = snap.durationMs
                                            ?: priorEpisodes.firstOrNull { it.id == snap.episodeId }?.durationMs,
                                        isStopped = true,
                                        clientSeq = repository.allocateClientPlaybackSeq(),
                                    )
                                }.onSuccess {
                                    queuedProgressRestore = true
                                }.onFailure {
                                    episodeRestoreFailures += 1
                                }
                            }
                        }
                    } else {
                        // Use the pre-suspension snapshot `restoredMovieResumeMs` — NEVER read mutable
                        // `_uiState.value.detail` after awaiting network, as fast navigation to Home
                        // or another movie would lose or cross-contaminate resume timestamps!
                        if (restoredMovieResumeMs > 0L) {
                            val srcId = det.preferredMediaSourceId ?: det.mediaSources.firstOrNull()?.id ?: det.id
                            repository.recordOfflineCachedPlaybackProgress(
                                serverId = serverId,
                                itemId = det.id,
                                mediaSourceId = srcId,
                                positionMs = restoredMovieResumeMs,
                                durationMs = det.durationMs,
                                isStopped = true,
                                clientSeq = repository.allocateClientPlaybackSeq(),
                            )
                            queuedProgressRestore = true
                        }
                    }
                    if (queuedProgressRestore && MobileNetworkHelper.isNetworkConnected(appContext)) {
                        runCatchingCancellable { repository.flushOfflinePlaybackEvents() }
                    }
                }
                episodeRestoreFailures
            }.onSuccess { episodeRestoreFailures ->
                if (!nextPlayed) {
                    // Consume restore snapshots ONLY when all episodes restored cleanly; retain
                    // series snapshots if any per-episode restore failed on a flaky network.
                    prefsStore.clearWatchedRestoreSnapshot(profileId, serverId, det.id)
                    if (episodeRestoreFailures == 0) {
                        prefsStore.clearSeriesWatchedRestoreSnapshots(profileId, serverId, det.id)
                        lastSeriesPlayedSnapshots = lastSeriesPlayedSnapshots - snapshotKey
                    }
                }
                if (profileGen.get() != startProfileGen) return@launch
                val restoredPos = restoredMovieResumeMs
                val restoredEpResume = seriesSnapshotsToRestore?.firstOrNull { it.resumePositionMs > 0L }?.resumePositionMs ?: 0L
                val msg = when {
                    nextPlayed -> "已标记为观看完成"
                    episodeRestoreFailures > 0 -> "已取消已看标记，但有 $episodeRestoreFailures 集进度恢复失败（已保留备份）"
                    restoredPos > 0L -> "已撤销已看，恢复进度至 ${formatMobileTimeMs(restoredPos)}"
                    restoredEpResume > 0L -> "已撤销已看，恢复分集进度至 ${formatMobileTimeMs(restoredEpResume)}"
                    else -> "已取消已看标记"
                }
                val snapById = seriesSnapshotsToRestore?.associateBy { it.episodeId }.orEmpty()
                _uiState.update { st ->
                    val updatedPct = if (nextPlayed) 100.0 else restoredMoviePlayedPct
                    val updatedResume = if (nextPlayed) 0L else restoredPos
                    fun patchCard(c: MediaCard): MediaCard =
                        if (c.id == det.id) c.copy(playedPercentage = updatedPct, resumePositionMs = updatedResume) else c
                    val patchedEpisodes = if (isSeries) {
                        st.detailEpisodes.map { ep ->
                            if (nextPlayed) {
                                ep.copy(playedPercentage = 100.0, resumePositionMs = 0L)
                            } else {
                                val snap = snapById[ep.id]
                                if (snap != null) {
                                    ep.copy(
                                        playedPercentage = snap.playedPercentage,
                                        resumePositionMs = snap.resumePositionMs,
                                    )
                                } else {
                                    ep.copy(playedPercentage = 0.0)
                                }
                            }
                        }
                    } else {
                        st.detailEpisodes
                    }
                    st.copy(
                        detailEpisodes = patchedEpisodes,
                        homeData = st.homeData?.let { h ->
                            h.copy(
                                resumeItems = if (nextPlayed) {
                                    h.resumeItems.filterNot { it.id == det.id }
                                } else {
                                    h.resumeItems.map(::patchCard)
                                },
                                favoriteItems = h.favoriteItems.map(::patchCard),
                                latestSections = h.latestSections.map { sec ->
                                    sec.copy(items = sec.items.map(::patchCard))
                                },
                            )
                        },
                        libraryItems = st.libraryItems.map(::patchCard),
                    )
                }
                homeNeedsSilentRefresh = true
                if (nextPlayed) {
                    showToast(msg, actionLabel = "撤销", onAction = ::toggleDetailPlayed)
                } else {
                    showToast(msg)
                }
            }.onFailure { err ->
                suppressedOfflineProgressRecordKey = null
                // Roll back optimistic local offline bookmark mutations so weak-network failures
                // NEVER zero out or corrupt on-disk cached playback positions.
                if (isSeries) {
                    capturedOfflineSeriesResumeByEp.forEach { (epId, prevPos) ->
                        offlineManager.resetPlaybackProgressForUnplayed(
                            profileId = profileId,
                            serverId = serverId,
                            itemId = det.id,
                            episodeId = epId,
                            targetPositionMs = prevPos,
                        )
                    }
                } else {
                    offlineManager.resetPlaybackProgressForUnplayed(
                        profileId = profileId,
                        serverId = serverId,
                        itemId = if (isEpDet) det.seriesId!! else det.id,
                        episodeId = if (isEpDet) det.id else null,
                        targetPositionMs = capturedDetailOfflinePrevMs,
                    )
                }
                if (profileGen.get() == startProfileGen && detailGen.get() == startDetailGen) {
                    _uiState.update { it.copy(detail = det, detailEpisodes = priorEpisodes) }
                    showToast(err.message ?: "更新观看状态失败", isError = true)
                }
            }
        }
    }

    fun rememberDetailMediaSource(
        itemId: String,
        seriesId: String?,
        source: MediaSourceSummary,
    ) {
        if (_uiState.value.kidsBorrowingPersonalServer || _uiState.value.activeServer == null) return
        val srvId = _uiState.value.activeServer?.id
        if (!srvId.isNullOrBlank()) {
            prefsStore.saveRememberedEditionHint(
                profileId = activeIsolationProfileId(),
                serverId = srvId,
                itemId = itemId,
                seriesId = seriesId,
                mediaSourceId = source.id,
                mediaSourceName = source.name,
                mediaSourceBadge = source.videoBadge,
            )
        }
        _uiState.update { st ->
            val curDet = st.detail
            val updatedDet = if (curDet != null && curDet.id == itemId && curDet.mediaSources.any { it.id == source.id }) {
                curDet.copy(preferredMediaSourceId = source.id)
            } else {
                curDet
            }
            val updatedPrimaryPref = if (st.detailPrimaryEpisodeSources.any { it.id == source.id }) {
                source.id
            } else {
                st.detailPrimaryEpisodePreferredSourceId
            }
            st.copy(detail = updatedDet, detailPrimaryEpisodePreferredSourceId = updatedPrimaryPref)
        }
        scope.launch {
            runCatchingCancellable {
                repository.savePlaybackSelection(
                    PlaybackSelectionMemoryInput(
                        itemId = itemId,
                        seriesId = seriesId,
                        updateMediaSource = true,
                        mediaSourceId = source.id,
                        mediaSourceName = source.name,
                        mediaSourceBadge = source.videoBadge,
                    ),
                )
            }
        }
    }

    private fun resolveKnownSeriesTitleLocally(seriesId: String, fallback: String): String {
        val st = _uiState.value
        val fromOffline = offlineManager.records.value.values.firstOrNull {
            it.itemId == seriesId && it.title.isNotBlank()
        }?.title
        if (!fromOffline.isNullOrBlank()) return fromOffline
        val home = st.homeData
        if (home != null) {
            val allCards = home.resumeItems + home.favoriteItems + home.latestSections.flatMap { it.items }
            allCards.firstOrNull { it.id == seriesId && it.title.isNotBlank() }?.let { return it.title }
        }
        st.libraryItems.firstOrNull { it.id == seriesId && it.title.isNotBlank() }?.let { return it.title }
        st.searchResults.firstOrNull { it.id == seriesId && it.title.isNotBlank() }?.let { return it.title }
        val activePlanTitle = st.activePlan?.takeIf { it.seriesId == seriesId }?.title
            ?.substringBefore(" · ")?.trim()?.takeIf { it.isNotEmpty() }
        if (activePlanTitle != null) return activePlanTitle
        return fallback
    }

    fun startOfflineDownloadForDetail(
        episode: EpisodeItem? = null,
        selectedMediaSourceId: String? = null,
        preferredSourceName: String? = null,
        preferredSourceBadge: String? = null,
    ) {
        val det = _uiState.value.detail ?: return
        val server = _uiState.value.activeServer ?: return
        val effectiveEpisode = episode ?: if (det.itemType.equals("Series", ignoreCase = true)) {
            pickBestEpisodeFromList(
                _uiState.value.detailEpisodes,
                buildSeriesOfflineResumeMap(det.id, _uiState.value.detailEpisodes),
            )
        } else {
            null
        }
        if (det.itemType.equals("Series", ignoreCase = true) && effectiveEpisode == null) {
            showToast("正在加载分集列表，请稍候再试")
            return
        }
        onRequestNotificationPermissionCallback()
        // Normalize ALL Episode-context downloads (whether downloading the Episode detail itself OR
        // another episode from the season list below it) so the 4-tuple isolation key ALWAYS anchors
        // on the parent Series id (`seriesId::episodeId`).
        val isDetailAnEpisode = det.itemType.equals("Episode", ignoreCase = true) && !det.seriesId.isNullOrBlank()
        val normalizedItemId = if (isDetailAnEpisode) det.seriesId!! else det.id
        val normalizedEpisodeId = effectiveEpisode?.id ?: if (isDetailAnEpisode) det.id else null
        val normalizedSubtitle = when {
            effectiveEpisode != null -> {
                val s = effectiveEpisode.seasonNumber ?: 1
                val e = effectiveEpisode.episodeNumber ?: 1
                "${formatSeasonEpisodeCode(s, e)} · ${effectiveEpisode.title}"
            }
            isDetailAnEpisode -> det.title
            else -> null
        }
        val effectiveMediaSourceId = selectedMediaSourceId?.takeIf { it.isNotBlank() }
            ?: if (effectiveEpisode == null) {
                det.preferredMediaSourceId ?: det.mediaSources.firstOrNull()?.id
            } else {
                null
            }
        val profileId = activeIsolationProfileId()
        val enqueueWithTitle: (String) -> Unit = { resolvedTitle ->
            val targetKey = io.github.luissuarez.frama.domain.offlineIsolationKey(
                profileId,
                server.id,
                normalizedItemId,
                normalizedEpisodeId,
            )
            val existingRec = offlineManager.findRecord(profileId, server.id, normalizedItemId, normalizedEpisodeId)
            if (_uiState.value.playingOfflineRecord?.key == targetKey &&
                MobileOfflineDownloadManager.isSwitchingOfflineMediaSource(
                    existingRec?.mediaSourceId,
                    effectiveMediaSourceId,
                )
            ) {
                exitPlayer()
            }
            val targetInitialCompleted = if (effectiveEpisode != null) {
                (effectiveEpisode.playedPercentage ?: 0.0) >= 95.0
            } else {
                det.isPlayed
            }
            val outcome = offlineManager.enqueueOrResumeDownload(
                profileId = profileId,
                serverId = server.id,
                itemId = normalizedItemId,
                episodeId = normalizedEpisodeId,
                mediaSourceId = effectiveMediaSourceId,
                title = resolvedTitle,
                subtitle = normalizedSubtitle,
                posterUrl = effectiveEpisode?.posterUrl ?: det.posterUrl,
                durationMs = effectiveEpisode?.durationMs ?: det.durationMs,
                seasonNumber = effectiveEpisode?.seasonNumber,
                episodeNumber = effectiveEpisode?.episodeNumber,
                initialResumePositionMs = effectiveEpisode?.resumePositionMs ?: det.resumePositionMs,
                preferredSourceName = preferredSourceName,
                preferredSourceBadge = preferredSourceBadge,
                initialCloudCompleted = targetInitialCompleted,
            )
            when (outcome.status) {
                MobileOfflineDownloadManager.OfflineEnqueueStatus.BLOCKED ->
                    showToast(outcome.message ?: "无法加入离线缓存队列", isError = true)
                MobileOfflineDownloadManager.OfflineEnqueueStatus.REPLACED_SOURCE_ENQUEUED ->
                    showToast("已切换片源版本并重新加入离线缓存队列")
                MobileOfflineDownloadManager.OfflineEnqueueStatus.ALREADY_COMPLETED ->
                    showToast(outcome.message ?: "当前版本已完成离线缓存")
                MobileOfflineDownloadManager.OfflineEnqueueStatus.ALREADY_ACTIVE ->
                    showToast(outcome.message ?: "该条目已在离线缓存队列中")
                MobileOfflineDownloadManager.OfflineEnqueueStatus.ENQUEUED ->
                    showToast("已加入离线缓存队列")
            }
        }
        if (isDetailAnEpisode) {
            val knownLocal = resolveKnownSeriesTitleLocally(normalizedItemId, fallback = "")
            if (knownLocal.isNotBlank()) {
                enqueueWithTitle(knownLocal)
            } else {
                scope.launch {
                    val fetchedSeriesTitle = runCatchingCancellable {
                        repository.getItemDetail(normalizedItemId).title
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: det.title
                    enqueueWithTitle(fetchedSeriesTitle)
                }
            }
        } else {
            enqueueWithTitle(det.title)
        }
    }

    /**
     * Batch-enqueue every uncached episode in the currently selected season for one-tap trip prep.
     * Passes explicit [selectedMediaSourceId] for [primaryEpisodeId] and explicit
     * [preferredSourceName]/[preferredSourceBadge] for sibling episodes so multi-version selection
     * has ZERO async SQLite write/read race AND works seamlessly in Kids Readonly Borrow mode.
     */
    fun startOfflineDownloadForSeason(
        primaryEpisodeId: String? = null,
        selectedMediaSourceId: String? = null,
        preferredSourceName: String? = null,
        preferredSourceBadge: String? = null,
    ) {
        val det = _uiState.value.detail ?: return
        val server = _uiState.value.activeServer ?: return
        val episodes = _uiState.value.detailEpisodes
        if (episodes.isEmpty()) {
            showToast("当前季暂无可缓存分集")
            return
        }
        onRequestNotificationPermissionCallback()
        val isDetailAnEpisode = det.itemType.equals("Episode", ignoreCase = true) && !det.seriesId.isNullOrBlank()
        val seriesId = if (isDetailAnEpisode) det.seriesId!! else det.id
        val profileId = activeIsolationProfileId()
        val enqueueSeasonWithTitle: (String) -> Unit = { resolvedSeriesTitle ->
            var queued = 0
            var firstBlocked: String? = null
            for (ep in episodes) {
                val s = ep.seasonNumber ?: 1
                val e = ep.episodeNumber ?: 1
                val epSourceId = if (ep.id == primaryEpisodeId) selectedMediaSourceId?.takeIf { it.isNotBlank() } else null
                val existing = offlineManager.findRecord(profileId, server.id, seriesId, ep.id)
                val switchingVersion = MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                    existing = existing,
                    requestedSourceId = epSourceId,
                    preferredSourceName = preferredSourceName,
                    preferredSourceBadge = preferredSourceBadge,
                )
                if (!switchingVersion && (
                        existing?.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED ||
                            existing?.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.DOWNLOADING ||
                            existing?.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.QUEUED
                        )
                ) {
                    continue
                }
                val outcome = offlineManager.enqueueOrResumeDownload(
                    profileId = profileId,
                    serverId = server.id,
                    itemId = seriesId,
                    episodeId = ep.id,
                    mediaSourceId = epSourceId,
                    title = resolvedSeriesTitle,
                    subtitle = "${formatSeasonEpisodeCode(s, e)} · ${ep.title}",
                    posterUrl = ep.posterUrl ?: det.posterUrl,
                    durationMs = ep.durationMs,
                    seasonNumber = ep.seasonNumber,
                    episodeNumber = ep.episodeNumber,
                    initialResumePositionMs = ep.resumePositionMs,
                    preferredSourceName = preferredSourceName,
                    preferredSourceBadge = preferredSourceBadge,
                    initialCloudCompleted = (ep.playedPercentage ?: 0.0) >= 95.0,
                )
                when (outcome.status) {
                    MobileOfflineDownloadManager.OfflineEnqueueStatus.BLOCKED -> {
                        firstBlocked = outcome.message
                        break
                    }
                    MobileOfflineDownloadManager.OfflineEnqueueStatus.ENQUEUED,
                    MobileOfflineDownloadManager.OfflineEnqueueStatus.REPLACED_SOURCE_ENQUEUED -> {
                        queued += 1
                    }
                    MobileOfflineDownloadManager.OfflineEnqueueStatus.ALREADY_COMPLETED,
                    MobileOfflineDownloadManager.OfflineEnqueueStatus.ALREADY_ACTIVE -> Unit
                }
            }
            when {
                firstBlocked != null -> showToast(firstBlocked, isError = true)
                queued > 0 -> showToast("已将本季 $queued 集加入离线缓存队列")
                else -> showToast("本季分集均已缓存或在队列中")
            }
        }
        if (isDetailAnEpisode) {
            val knownLocal = resolveKnownSeriesTitleLocally(seriesId, fallback = "")
            if (knownLocal.isNotBlank()) {
                enqueueSeasonWithTitle(knownLocal)
            } else {
                scope.launch {
                    val fetchedSeriesTitle = runCatchingCancellable {
                        repository.getItemDetail(seriesId).title
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: det.title
                    enqueueSeasonWithTitle(fetchedSeriesTitle)
                }
            }
        } else {
            enqueueSeasonWithTitle(det.title)
        }
    }

    // ======================== Playback Session ========================

    /**
     * Persist and queue offline playback progress for the currently playing local cache record
     * (used on episode switch, auto-play next, app backgrounding, and player exit) so offline
     * binge-watching NEVER loses progress or misses cloud `Stopped` sync.
     */
    /**
     * Immediately persist the current or explicit playback position into local offline index
     * on interactive user actions (pause, scrub seek, double-tap ±10s, PiP controls, sleep timer)
     * so killing the process before the 12s periodic tick NEVER loses recent offline progress.
     */
    fun checkpointOfflineInteraction(explicitPositionMs: Long? = null) {
        val offlineRec = _uiState.value.playingOfflineRecord ?: return
        if (suppressedOfflineProgressRecordKey == offlineRec.key) return
        val posMs = (explicitPositionMs ?: playerEngine.currentPositionMs()).coerceAtLeast(0L)
        offlineManager.updatePlaybackProgress(offlineRec.key, posMs)
    }

    private fun lookupPosterUrlForItem(itemId: String, seriesId: String?): String? {
        val st = _uiState.value
        val det = st.detail
        if (det != null && (det.id == itemId || (seriesId != null && det.id == seriesId))) {
            det.posterUrl?.takeIf { it.isNotBlank() }?.let { return it }
        }
        st.detailEpisodes.firstOrNull { it.id == itemId }?.posterUrl?.takeIf { it.isNotBlank() }?.let { return it }
        st.playerSeasonEpisodes.firstOrNull { it.id == itemId }?.posterUrl?.takeIf { it.isNotBlank() }?.let { return it }
        st.episodeContext.seasonEpisodes.firstOrNull { it.id == itemId }?.posterUrl?.takeIf { it.isNotBlank() }?.let { return it }
        val home = st.homeData
        if (home != null) {
            val allCards = home.resumeItems + home.favoriteItems + home.latestSections.flatMap { it.items }
            allCards.firstOrNull { it.id == itemId || (seriesId != null && it.id == seriesId) }
                ?.posterUrl?.takeIf { it.isNotBlank() }?.let { return it }
        }
        st.libraryItems.firstOrNull { it.id == itemId || (seriesId != null && it.id == seriesId) }
            ?.posterUrl?.takeIf { it.isNotBlank() }?.let { return it }
        st.searchResults.firstOrNull { it.id == itemId || (seriesId != null && it.id == seriesId) }
            ?.posterUrl?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    fun checkpointActiveOfflineProgress(
        markStopped: Boolean,
        flushIfOnline: Boolean = true,
        forceCompleted: Boolean = false,
    ): Job? {
        val offlineRec = _uiState.value.playingOfflineRecord ?: return null
        if (!forceCompleted && suppressedOfflineProgressRecordKey == offlineRec.key) return null
        val rawPosMs = playerEngine.currentPositionMs().coerceAtLeast(0L)
        val engineTransport = playerEngine.state.value.transport
        val posMs = when {
            forceCompleted -> offlineRec.durationMs?.takeIf { it > 0L } ?: rawPosMs
            rawPosMs == 0L && engineTransport == TransportState.IDLE -> {
                // Guard against overwriting an existing offline bookmark with 0L if the player
                // engine was already released or reset to IDLE before checkpointing.
                offlineManager.findRecord(
                    profileId = offlineRec.profileId,
                    serverId = offlineRec.serverId,
                    itemId = offlineRec.itemId,
                    episodeId = offlineRec.episodeId,
                )?.lastPositionMs ?: offlineRec.lastPositionMs
            }
            else -> rawPosMs
        }
        offlineManager.updatePlaybackProgress(offlineRec.key, posMs)
        // Run on process-lived ioScope + NonCancellable so releaseSharedPlayerResources() cancelling
        // holderScope NEVER aborts the UniFFI Stopped sync enqueue / online flush mid-flight.
        return ioScope.launch {
            withContext(NonCancellable) {
                runCatchingCancellable {
                    repository.recordOfflineCachedPlaybackProgress(
                        serverId = offlineRec.serverId,
                        itemId = offlineRec.episodeId ?: offlineRec.itemId,
                        mediaSourceId = offlineRec.mediaSourceId.ifEmpty { "offline-local" },
                        positionMs = posMs,
                        durationMs = offlineRec.durationMs,
                        isStopped = markStopped,
                        clientSeq = repository.allocateClientPlaybackSeq(),
                    )
                    if (flushIfOnline && MobileNetworkHelper.isNetworkConnected(appContext)) {
                        runCatchingCancellable { repository.flushOfflinePlaybackEvents() }
                    }
                }
            }
        }
    }

    /**
     * Play a media card from Home Hero / Continue Watching safely:
     * when the card is a container `Series` (which holds no direct MediaSource on Emby/Jellyfin),
     * resolve across seasons (skipping Season 0 Specials) to the active in-progress or next
     * unplayed episode before starting playback, guarded by generation tokens.
     */
    fun playMediaCard(itemId: String, itemType: String) {
        if (!itemType.equals("Series", ignoreCase = true)) {
            playItem(itemId)
            return
        }
        val expectedServerId = _uiState.value.activeServer?.id
        val expectedProfileGen = profileGen.get()
        val expectedPlaybackGen = playbackGen.incrementAndGet()
        val expectedBorrowingKids = _uiState.value.kidsModeActive && _uiState.value.kidsBorrowingPersonalServer
        scope.launch {
            val targetEpId = runCatchingCancellable {
                val seasons = repository.getSeasons(itemId)
                resolveBestSeriesTarget(
                    seriesId = itemId,
                    seasons = seasons,
                    borrowingKids = expectedBorrowingKids,
                ).targetEpisode?.id
            }.getOrNull()
            if (_uiState.value.activeServer?.id != expectedServerId ||
                profileGen.get() != expectedProfileGen ||
                playbackGen.get() != expectedPlaybackGen
            ) {
                return@launch
            }
            if (!targetEpId.isNullOrBlank()) {
                playItem(targetEpId)
            } else {
                openDetail(itemId)
            }
        }
    }

    private fun lookupCloudResumeState(itemId: String): CloudResumeState {
        val st = _uiState.value
        if (st.kidsBorrowingPersonalServer) return CloudResumeState.Unknown
        val detMatch = st.detail?.takeIf { it.id == itemId }
        val epMatches = listOfNotNull(
            st.detailEpisodes.firstOrNull { it.id == itemId },
            st.playerSeasonEpisodes.firstOrNull { it.id == itemId },
            st.episodeContext.seasonEpisodes.firstOrNull { it.id == itemId },
        )
        val home = st.homeData
        val cardMatches = buildList {
            home?.resumeItems?.firstOrNull { it.id == itemId }?.let(::add)
            home?.favoriteItems?.firstOrNull { it.id == itemId }?.let(::add)
            home?.latestSections?.forEach { sec ->
                sec.items.firstOrNull { it.id == itemId }?.let(::add)
            }
            st.libraryItems.firstOrNull { it.id == itemId }?.let(::add)
        }
        val isCloudCompleted = (detMatch?.isPlayed == true) ||
            epMatches.any { (it.playedPercentage ?: 0.0) >= 95.0 } ||
            cardMatches.any { (it.playedPercentage ?: 0.0) >= 95.0 }
        val maxInProgressMs = maxOf(
            detMatch?.takeIf { !it.isPlayed }?.resumePositionMs ?: 0L,
            epMatches.maxOfOrNull { ep ->
                if ((ep.playedPercentage ?: 0.0) < 95.0) ep.resumePositionMs else 0L
            } ?: 0L,
            cardMatches.maxOfOrNull { card ->
                if ((card.playedPercentage ?: 0.0) < 95.0) card.resumePositionMs else 0L
            } ?: 0L,
        )
        return when {
            isCloudCompleted -> CloudResumeState.Completed
            maxInProgressMs > 0L -> CloudResumeState.InProgress(maxInProgressMs)
            else -> CloudResumeState.Unknown
        }
    }

    fun playItem(
        itemId: String,
        mediaSourceId: String? = null,
        startFromBeginning: Boolean = false,
        bypassCellularCap: Boolean = false,
        preferOfflineCache: Boolean = true,
        overrideResumePositionMs: Long? = null,
        preferredSourceName: String? = null,
        preferredSourceBadge: String? = null,
        offlinePreferredSourceId: String? = mediaSourceId,
    ) {
        parentalGateGraceUntilMs = 0L
        suppressedOfflineProgressRecordKey = null
        // When a verified completed offline cache exists for this exact item/episode (and matches
        // the active or remembered multi-version preference), automatically play locally with zero data usage.
        val activeSrvId = _uiState.value.activeServer?.id
        val playingOfflineSrvId = _uiState.value.playingOfflineRecord?.serverId
        if (bypassCellularCap && !activeSrvId.isNullOrBlank()) {
            sessionCellularBypassServerIds += activeSrvId
        }
        val offlineLookupServerId = playingOfflineSrvId?.takeIf { it.isNotBlank() } ?: activeSrvId
        val activeCellularCapBps = resolveCellularMaxBitrateBps(bypassCellularCap)
        val isoProfileId = activeIsolationProfileId()
        var pendingAsyncEditionVerifyOfflineRec: OfflineDownloadRecord? = null
        if (preferOfflineCache && !bypassCellularCap && !offlineLookupServerId.isNullOrBlank()) {
            val isOfflineNow = !MobileNetworkHelper.isNetworkConnected(appContext)
            // When tapping from Home Hero / Continue Watching where caller didn't pass an explicit
            // edition hint, consult our zero-latency persisted edition mirror (keyed by item/series)
            // so a cached 720p lightweight file NEVER hijacks a remembered 4K edition on Wi-Fi.
            val callerHasEditionHint = !offlinePreferredSourceId.isNullOrBlank() ||
                !preferredSourceName.isNullOrBlank() ||
                !preferredSourceBadge.isNullOrBlank()
            val mirroredHint = if (!callerHasEditionHint && !_uiState.value.kidsBorrowingPersonalServer) {
                val anyCompleted = offlineManager.findCompletedRecordForPlayback(
                    profileId = isoProfileId,
                    serverId = offlineLookupServerId,
                    targetItemId = itemId,
                    allowFallbackAnyCompleted = true,
                )
                val inferredSeriesId = anyCompleted?.takeIf { !it.episodeId.isNullOrBlank() }?.itemId
                    ?: _uiState.value.detail?.takeIf { it.id == itemId }?.seriesId
                prefsStore.getRememberedEditionHint(
                    profileId = isoProfileId,
                    serverId = offlineLookupServerId,
                    itemId = itemId,
                    seriesId = inferredSeriesId,
                )
            } else {
                null
            }
            val effectiveOfflineSourceId = offlinePreferredSourceId ?: mirroredHint?.mediaSourceId
            val effectiveOfflineName = preferredSourceName ?: mirroredHint?.mediaSourceName
            val effectiveOfflineBadge = preferredSourceBadge ?: mirroredHint?.mediaSourceBadge

            val exactCached = offlineManager.findCompletedRecordForPlayback(
                profileId = isoProfileId,
                serverId = offlineLookupServerId,
                targetItemId = itemId,
                requestedMediaSourceId = effectiveOfflineSourceId,
                preferredSourceName = effectiveOfflineName,
                preferredSourceBadge = effectiveOfflineBadge,
                allowFallbackAnyCompleted = false,
            )
            // Under 5G cellular cap (when the user did NOT manually pin a specific high-bitrate
            // source in this click), reuse any local completed lightweight cache within cap rather
            // than burning cellular data re-streaming the same 1080p/720p version!
            val cellularCapCached = if (exactCached == null &&
                !isOfflineNow &&
                activeCellularCapBps != null &&
                mediaSourceId.isNullOrBlank()
            ) {
                offlineManager.findCompletedRecordForCellularCap(
                    profileId = isoProfileId,
                    serverId = offlineLookupServerId,
                    targetItemId = itemId,
                    cellularCapBps = activeCellularCapBps,
                )
            } else {
                null
            }
            val offlineFallbackCached = if (exactCached == null && cellularCapCached == null && isOfflineNow) {
                offlineManager.findCompletedRecordForPlayback(
                    profileId = isoProfileId,
                    serverId = offlineLookupServerId,
                    targetItemId = itemId,
                    allowFallbackAnyCompleted = true,
                )
            } else {
                null
            }
            val cached = exactCached ?: cellularCapCached ?: offlineFallbackCached
            val needsRemoteEditionCrossCheck = exactCached != null &&
                !callerHasEditionHint &&
                mirroredHint == null &&
                !isOfflineNow &&
                activeCellularCapBps == null &&
                activeSrvId == exactCached.serverId &&
                !_uiState.value.kidsBorrowingPersonalServer
            if (cached != null && !needsRemoteEditionCrossCheck) {
                val toastLabel = when {
                    exactCached != null -> "已从本地离线缓存直读（免流量）"
                    cellularCapCached != null -> {
                        val badge = cellularCapCached.videoBadge?.substringBefore("·")?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: "轻量"
                        "5G 限码下已直读本地 $badge 缓存（免流量）"
                    }
                    else -> "当前离线，已自动直读本地已缓存版本"
                }
                launchCachedOfflinePlayback(
                    cached = cached,
                    itemId = itemId,
                    activeSrvId = activeSrvId,
                    startFromBeginning = startFromBeginning,
                    overrideResumePositionMs = overrideResumePositionMs,
                    toastMessage = toastLabel,
                )
                return
            } else if (needsRemoteEditionCrossCheck) {
                // Local cache exists & local edition mirror had no record (e.g. cold start after
                // remembering 4K on another device or before mirror existed): verify against Rust
                // Core's SQLite preferredMediaSourceId inside the coroutine before launching.
                pendingAsyncEditionVerifyOfflineRec = exactCached
            }
        }
        // Guard multi-server offline playback: never send an itemId from offline server A to active server B.
        if (!playingOfflineSrvId.isNullOrBlank() && playingOfflineSrvId != activeSrvId) {
            MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(false)
            showToast("该分集尚未缓存且来自其他服务器，请切回原服务器后在线播放", isError = true)
            return
        }

        val current = _uiState.value.route
        val nextStack = if (current is MobileRoute.Player) {
            _uiState.value.backStack
        } else {
            _uiState.value.backStack + current
        }
        // Finalize/pause any currently active playback immediately when switching episodes/items
        // so a resolution failure NEVER leaves the previous episode ghost-playing behind an error overlay
        // AND any prior offline episode cleanly checkpoints & enqueues its Stopped sync event.
        if (current is MobileRoute.Player) {
            if (_uiState.value.playingOfflineRecord != null) {
                checkpointActiveOfflineProgress(markStopped = true, flushIfOnline = true)
                playerEngine.pause()
            } else {
                sessionController.finishSession(releaseEngine = false)
                playerEngine.pause()
            }
        }
        val gen = playbackGen.incrementAndGet()
        playerSeasonGen.incrementAndGet()
        lastHandledEndedSessionId = null
        subtitleOpJob?.cancel()
        subtitleOpJob = null
        introUndoClearJob?.cancel()
        introUndoClearJob = null
        _uiState.update {
            it.copy(
                route = MobileRoute.Player(itemId = itemId, mediaSourceId = mediaSourceId),
                backStack = nextStack,
                activeSheet = null,
                // Clear stale previous-episode activePlan when switching items so a resolution error
                // NEVER causes retry or network-restore to fall back to the previous episode.
                activePlan = if (it.activePlan?.itemId == itemId) it.activePlan else null,
                playerLoading = true,
                playerError = null,
                playerErrorCanBypassCellularCap = false,
                meteredPlaybackPauseNotice = false,
                playingOfflineRecord = null,
                remoteSubtitleCandidates = emptyList(),
                remoteSubtitleSearching = false,
                lastIntroSkipPositionMs = null,
            )
        }

        scope.launch {
            try {
            if (pendingAsyncEditionVerifyOfflineRec != null) {
                val candidate = pendingAsyncEditionVerifyOfflineRec!!
                val remoteDetail = runCatchingCancellable { repository.getItemDetail(itemId) }.getOrNull()
                if (playbackGen.get() != gen || _uiState.value.route !is MobileRoute.Player) {
                    return@launch
                }
                val prefSrc = remoteDetail?.preferredMediaSourceId?.let { pid ->
                    remoteDetail.mediaSources.firstOrNull { it.id == pid }
                }
                if (prefSrc != null && !activeSrvId.isNullOrBlank()) {
                    prefsStore.saveRememberedEditionHint(
                        profileId = isoProfileId,
                        serverId = activeSrvId,
                        itemId = itemId,
                        seriesId = remoteDetail.seriesId,
                        mediaSourceId = prefSrc.id,
                        mediaSourceName = prefSrc.name,
                        mediaSourceBadge = prefSrc.videoBadge,
                    )
                }
                val conflictsWithRemembered = prefSrc != null &&
                    MobileOfflineDownloadManager.isSwitchingOfflinePreferredVersion(
                        existing = candidate,
                        requestedSourceId = prefSrc.id,
                        preferredSourceName = prefSrc.name,
                        preferredSourceBadge = prefSrc.videoBadge,
                    )
                if (!conflictsWithRemembered) {
                    launchCachedOfflinePlayback(
                        cached = candidate,
                        itemId = itemId,
                        activeSrvId = activeSrvId,
                        startFromBeginning = startFromBeginning,
                        overrideResumePositionMs = overrideResumePositionMs,
                        toastMessage = "已从本地离线缓存直读（免流量）",
                    )
                    return@launch
                }
            }
            runCatchingCancellable {
                val maxBitrate = resolveCellularMaxBitrateBps(bypassCellularCap)
                val effectiveSourceId = mediaSourceId?.takeIf { it.isNotBlank() }
                    ?: if (maxBitrate == null &&
                        (!preferredSourceName.isNullOrBlank() || !preferredSourceBadge.isNullOrBlank())
                    ) {
                        runCatchingCancellable {
                            val epDetail = repository.getItemDetail(itemId)
                            MobileOfflineDownloadManager.matchPreferredOfflineMediaSourceId(
                                sources = epDetail.mediaSources,
                                preferredName = preferredSourceName,
                                preferredBadge = preferredSourceBadge,
                            )
                        }.getOrNull()
                    } else {
                        null
                    }
                val resolvedPlan = sessionController.resolvePlaybackManaged(
                    itemId = itemId,
                    mediaSourceId = effectiveSourceId,
                    maxBitrateBps = maxBitrate,
                )
                val poster = resolvedPlan.posterUrl ?: lookupPosterUrlForItem(resolvedPlan.itemId, resolvedPlan.seriesId)
                val enrichedPlan = attachIsolatedLocalSubtitles(resolvedPlan).let { p ->
                    if (poster != null && p.posterUrl == null) p.copy(posterUrl = poster) else p
                }
                val epCtx = runCatchingCancellable { repository.getEpisodePlaybackContext(itemId) }
                    .getOrDefault(EpisodePlaybackContext())
                enrichedPlan to epCtx
            }.onSuccess { (plan, epCtx) ->
                if (playbackGen.get() != gen || _uiState.value.route !is MobileRoute.Player) {
                    sessionController.revokeDiscardedPlan(plan)
                    return@launch
                }
                MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(false)
                val effectiveStartFromBeginning = startFromBeginning || _uiState.value.kidsBorrowingPersonalServer
                val startPos = when {
                    effectiveStartFromBeginning -> 0L
                    overrideResumePositionMs != null -> overrideResumePositionMs.coerceAtLeast(0L)
                    else -> plan.resumePositionMs
                }
                val localSubs = queryLocalSubtitlesForPlan(plan)
                val safeEpCtx = if (_uiState.value.kidsBorrowingPersonalServer) {
                    epCtx.copy(seasonEpisodes = epCtx.seasonEpisodes.map(::sanitizeEpisodeForKidsBorrow))
                } else {
                    epCtx
                }
                _uiState.update {
                    it.copy(
                        playerLoading = false,
                        playerError = null,
                        playerErrorCanBypassCellularCap = false,
                        activePlan = plan,
                        episodeContext = safeEpCtx,
                        playerLocalSubtitles = localSubs,
                        playerSeasons = emptyList(),
                        playerSelectedSeasonId = safeEpCtx.seasonId,
                        playerSeasonEpisodes = safeEpCtx.seasonEpisodes,
                        playerSeasonEpisodesLoading = false,
                        playerSeasonEpisodesError = null,
                    )
                }
                playerEngine.setPreferChineseSubtitle(_uiState.value.mobileSettings.preferChineseSubtitle)
                playerEngine.setVideoAspectMode(_uiState.value.aspectMode)
                playerEngine.setVideoTrackDisabled(_uiState.value.audioOnlyMode)
                sessionController.startSession(plan, startPos, autoPlay = true)
                startPeriodicProgressReporter()
                if (plan.seriesId.isNullOrBlank() && safeEpCtx.seasonEpisodes.isEmpty()) {
                    hydratePlayerMovieDetailIfNeeded(
                        itemId = plan.itemId,
                        expectedPlaybackGen = gen,
                        expectedServerId = _uiState.value.activeServer?.id,
                    )
                }
            }.onFailure { err ->
                if (playbackGen.get() != gen) return@launch
                MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(false)
                // Release any lingering prior decoder so nothing continues playing under the error dialog.
                sessionController.finishSession(releaseEngine = true)
                val canBypass = !bypassCellularCap &&
                    resolveCellularMaxBitrateBps(false) != null &&
                    isCellularBitrateCapError(
                        err = err,
                        isOnline = MobileNetworkHelper.isNetworkConnected(appContext),
                    )
                val rawErrMsg = err.message ?: "无法解析播放地址"
                val friendlyErr = if (rawErrMsg.contains("requested media source", ignoreCase = true) &&
                    rawErrMsg.contains("not found", ignoreCase = true)
                ) {
                    "当前分集不存在所选片源版本，请切换默认版本重试"
                } else {
                    redactSensitiveText(rawErrMsg)
                }
                _uiState.update {
                    it.copy(
                        playerLoading = false,
                        playerError = friendlyErr,
                        playerErrorCanBypassCellularCap = canBypass,
                    )
                }
            }
            } finally {
                if (playbackGen.get() == gen) {
                    MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(false)
                }
            }
        }
    }

    fun retryActivePlaybackOriginalQuality() {
        val route = _uiState.value.route as? MobileRoute.Player ?: return
        _uiState.value.activeServer?.id?.let { sessionCellularBypassServerIds += it }
        playItem(
            itemId = route.itemId,
            mediaSourceId = route.mediaSourceId,
            bypassCellularCap = true,
            preferOfflineCache = false,
        )
    }

    fun persistOriginalCellularQualityAndRetry() {
        updateCellularQuality(CellularQualityTier.ORIGINAL)
        retryActivePlaybackOriginalQuality()
        showToast("已记住：移动网络始终原画播放")
    }

    private fun launchCachedOfflinePlayback(
        cached: OfflineDownloadRecord,
        itemId: String,
        activeSrvId: String?,
        startFromBeginning: Boolean,
        overrideResumePositionMs: Long? = null,
        toastMessage: String,
    ) {
        val sameActiveSrv = activeSrvId == cached.serverId
        val cloudState = if (startFromBeginning || !sameActiveSrv) {
            CloudResumeState.Unknown
        } else {
            lookupCloudResumeState(itemId)
        }
        val resolvedResumeMs = overrideResumePositionMs?.coerceAtLeast(0L)
            ?: resolveOfflinePlaybackStartPositionMs(
                startFromBeginning = startFromBeginning,
                localResumeMs = cached.lastPositionMs,
                cloudState = cloudState,
                cloudCompletedBaseline = cached.cloudCompletedBaseline,
            )
        val cloudNewlyCompleted = cloudState is CloudResumeState.Completed && !cached.cloudCompletedBaseline
        if (cloudNewlyCompleted) {
            offlineManager.updateCloudCompletedBaseline(cached.key, true)
            if (cached.lastPositionMs > 0L) {
                offlineManager.updatePlaybackProgress(cached.key, 0L)
            }
        } else if (cloudState is CloudResumeState.InProgress && cached.cloudCompletedBaseline) {
            offlineManager.updateCloudCompletedBaseline(cached.key, false)
        }
        if (resolvedResumeMs > cached.lastPositionMs) {
            offlineManager.updatePlaybackProgress(cached.key, resolvedResumeMs)
        }
        playOfflineRecord(
            record = cached.copy(
                lastPositionMs = resolvedResumeMs,
                cloudCompletedBaseline = if (cloudNewlyCompleted) true else cached.cloudCompletedBaseline,
            ),
            startFromBeginning = startFromBeginning || cloudNewlyCompleted,
            overrideResumePositionMs = resolvedResumeMs,
        )
        showToast(toastMessage)
    }

    fun playOfflineRecord(
        record: OfflineDownloadRecord,
        startFromBeginning: Boolean = false,
        overrideResumePositionMs: Long? = null,
    ) {
        suppressedOfflineProgressRecordKey = null
        val latestRecord = offlineManager.findRecord(
            profileId = record.profileId,
            serverId = record.serverId,
            itemId = record.itemId,
            episodeId = record.episodeId,
        ) ?: record
        val effectiveOverrideMs = when {
            startFromBeginning -> 0L
            overrideResumePositionMs != null -> overrideResumePositionMs
            _uiState.value.activeServer?.id == latestRecord.serverId -> {
                val targetId = latestRecord.episodeId ?: latestRecord.itemId
                val cloudState = lookupCloudResumeState(targetId)
                val resolvedMs = resolveOfflinePlaybackStartPositionMs(
                    startFromBeginning = false,
                    localResumeMs = latestRecord.lastPositionMs,
                    cloudState = cloudState,
                    cloudCompletedBaseline = latestRecord.cloudCompletedBaseline,
                )
                val cloudNewlyCompleted = cloudState is CloudResumeState.Completed && !latestRecord.cloudCompletedBaseline
                if (cloudNewlyCompleted) {
                    offlineManager.updateCloudCompletedBaseline(latestRecord.key, true)
                    if (latestRecord.lastPositionMs > 0L) {
                        offlineManager.updatePlaybackProgress(latestRecord.key, 0L)
                    }
                } else if (cloudState is CloudResumeState.InProgress && latestRecord.cloudCompletedBaseline) {
                    offlineManager.updateCloudCompletedBaseline(latestRecord.key, false)
                }
                if (resolvedMs > latestRecord.lastPositionMs) {
                    offlineManager.updatePlaybackProgress(latestRecord.key, resolvedMs)
                }
                resolvedMs
            }
            else -> latestRecord.lastPositionMs
        }
        val plan = offlineManager.buildOfflinePlaybackPlan(
            record = latestRecord,
            overrideResumePositionMs = effectiveOverrideMs,
        )
        if (plan == null) {
            MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(false)
            showToast("本地缓存文件不可用，请重新缓存", isError = true)
            return
        }
        // Finalize any prior session cleanly (online or previous offline episode) so STOPPED
        // reports, offline progress checkpoints, and loopback relay grants never leak.
        val prevOffline = _uiState.value.playingOfflineRecord
        if (prevOffline != null && prevOffline.key != latestRecord.key) {
            checkpointActiveOfflineProgress(markStopped = true, flushIfOnline = true)
        } else if (prevOffline == null && _uiState.value.activePlan != null) {
            sessionController.finishSession(releaseEngine = false)
        }
        MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(false)
        val current = _uiState.value.route
        val nextStack = if (current is MobileRoute.Player) {
            _uiState.value.backStack
        } else {
            _uiState.value.backStack + current
        }
        val gen = playbackGen.incrementAndGet()
        playerSeasonGen.incrementAndGet()
        lastHandledEndedSessionId = null
        subtitleOpJob?.cancel()
        subtitleOpJob = null
        val offlineTrackMem = prefsStore.getOfflineTrackSelection(latestRecord.key)
        val enriched = attachIsolatedLocalSubtitles(plan).let { p ->
            if (offlineTrackMem != null) p.copy(rememberedSelection = offlineTrackMem) else p
        }
        val localSubs = queryLocalSubtitlesForPlan(enriched)

        // Preserve full series/episode binge-watching experience even during local offline playback:
        // seed immediately from matching in-memory detail episodes OR locally cached sibling episodes
        // (numerically sorted), then hydrate full server episode context asynchronously when online.
        val isEpisodeRecord = !latestRecord.episodeId.isNullOrBlank()
        val stSnapshot = _uiState.value
        parentalGateGraceUntilMs = 0L
        val sameServerActive = stSnapshot.activeServer?.id == latestRecord.serverId
        val matchingDetailEps = if (isEpisodeRecord &&
            sameServerActive &&
            (stSnapshot.detail?.id == latestRecord.itemId || stSnapshot.detail?.seriesId == latestRecord.itemId) &&
            stSnapshot.detailEpisodes.isNotEmpty()
        ) {
            stSnapshot.detailEpisodes
        } else {
            emptyList()
        }
        val cachedSiblings = if (isEpisodeRecord) {
            sortOfflineEpisodeRecords(
                offlineManager.recordsForProfile(latestRecord.profileId).filter {
                    it.serverId == latestRecord.serverId &&
                        it.itemId == latestRecord.itemId &&
                        it.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED &&
                        !it.episodeId.isNullOrBlank()
                },
            )
        } else {
            emptyList()
        }
        val initialEpisodes = if (matchingDetailEps.isNotEmpty()) {
            matchingDetailEps
        } else {
            cachedSiblings.mapIndexed { idx, rec ->
                EpisodeItem(
                    id = rec.episodeId!!,
                    title = rec.subtitle ?: rec.title,
                    seasonNumber = rec.seasonNumber ?: 1,
                    episodeNumber = rec.episodeNumber ?: (idx + 1),
                    overview = null,
                    posterUrl = rec.posterUrl,
                    durationMs = rec.durationMs,
                    resumePositionMs = rec.lastPositionMs,
                    playedPercentage = null,
                )
            }
        }
        val curEpIdx = initialEpisodes.indexOfFirst { it.id == latestRecord.episodeId }
        val initialNextEp = if (curEpIdx >= 0 && curEpIdx + 1 < initialEpisodes.size) {
            initialEpisodes[curEpIdx + 1]
        } else {
            null
        }
        val initialEpCtx = if (isEpisodeRecord) {
            EpisodePlaybackContext(
                seriesId = latestRecord.itemId,
                seasonId = stSnapshot.selectedSeasonId,
                seasonEpisodes = initialEpisodes,
                nextEpisode = initialNextEp,
            )
        } else {
            EpisodePlaybackContext()
        }
        val initialSeasons = if (isEpisodeRecord && sameServerActive && stSnapshot.detail?.id == latestRecord.itemId) {
            stSnapshot.detailSeasons
        } else {
            emptyList()
        }

        _uiState.update {
            it.copy(
                route = MobileRoute.Player(itemId = plan.itemId, offlineRecordKey = latestRecord.key),
                backStack = nextStack,
                activeSheet = null,
                playerLoading = false,
                playerError = null,
                playerErrorCanBypassCellularCap = false,
                meteredPlaybackPauseNotice = false,
                activePlan = enriched,
                playingOfflineRecord = latestRecord,
                episodeContext = initialEpCtx,
                playerSeasons = initialSeasons,
                playerSelectedSeasonId = initialEpCtx.seasonId,
                playerSeasonEpisodes = initialEpisodes,
                playerSeasonEpisodesLoading = false,
                playerSeasonEpisodesError = null,
                playerLocalSubtitles = localSubs,
                remoteSubtitleCandidates = emptyList(),
                remoteSubtitleSearching = false,
                lastIntroSkipPositionMs = null,
            )
        }
        playerEngine.setPreferChineseSubtitle(_uiState.value.mobileSettings.preferChineseSubtitle)
        playerEngine.setVideoAspectMode(_uiState.value.aspectMode)
        playerEngine.setVideoTrackDisabled(_uiState.value.audioOnlyMode)
        val startPos = if (startFromBeginning) 0L else enriched.resumePositionMs
        playerEngine.load(enriched, startPositionMs = startPos, autoPlay = true)
        startPeriodicProgressReporter()

        // Silently enrich full multi-season episode context or movie detail metadata when online
        // (strictly sanitized when Kids Readonly Borrow mode is active).
        if (_uiState.value.activeServer?.id == latestRecord.serverId &&
            MobileNetworkHelper.isNetworkConnected(appContext)
        ) {
            if (isEpisodeRecord) {
                scope.launch {
                    val remoteCtx = runCatchingCancellable {
                        repository.getEpisodePlaybackContext(latestRecord.episodeId!!)
                    }.getOrNull()
                    if (remoteCtx != null &&
                        playbackGen.get() == gen &&
                        _uiState.value.route is MobileRoute.Player &&
                        _uiState.value.playingOfflineRecord?.key == latestRecord.key
                    ) {
                        val safeRemoteCtx = if (_uiState.value.kidsBorrowingPersonalServer) {
                            remoteCtx.copy(
                                seasonEpisodes = remoteCtx.seasonEpisodes.map(::sanitizeEpisodeForKidsBorrow),
                                nextEpisode = remoteCtx.nextEpisode?.let(::sanitizeEpisodeForKidsBorrow),
                            )
                        } else {
                            remoteCtx
                        }
                        _uiState.update { st ->
                            st.copy(
                                episodeContext = safeRemoteCtx,
                                playerSelectedSeasonId = safeRemoteCtx.seasonId ?: st.playerSelectedSeasonId,
                                playerSeasonEpisodes = safeRemoteCtx.seasonEpisodes.ifEmpty { st.playerSeasonEpisodes },
                            )
                        }
                    }
                }
            } else {
                hydratePlayerMovieDetailIfNeeded(
                    itemId = latestRecord.itemId,
                    expectedPlaybackGen = gen,
                    expectedServerId = latestRecord.serverId,
                )
            }
        }
    }

    /**
     * When a movie is launched directly from Home (Continue Watching / Hero) or Offline Manager
     * without first visiting DetailScreen, hydrate `uiState.detail` asynchronously so the portrait
     * companion panel always renders full synopsis, genres, cast, favorite & watched actions.
     */
    private fun hydratePlayerMovieDetailIfNeeded(
        itemId: String,
        expectedPlaybackGen: Long,
        expectedServerId: String?,
    ) {
        val stNow = _uiState.value
        if (stNow.detail?.id == itemId) return
        if (expectedServerId != null && stNow.activeServer?.id != expectedServerId) return
        if (!MobileNetworkHelper.isNetworkConnected(appContext)) return
        val expectedProfileGen = profileGen.get()
        scope.launch {
            val loaded = runCatchingCancellable { repository.getItemDetail(itemId) }.getOrNull()
                ?: return@launch
            if (playbackGen.get() != expectedPlaybackGen ||
                profileGen.get() != expectedProfileGen ||
                _uiState.value.route !is MobileRoute.Player ||
                _uiState.value.activePlan?.itemId != itemId
            ) {
                return@launch
            }
            val safeDetail = if (_uiState.value.kidsBorrowingPersonalServer) {
                sanitizeDetailForKidsBorrow(loaded)
            } else {
                loaded
            }
            _uiState.update { it.copy(detail = safeDetail) }
        }
    }

    /**
     * Start/resume an offline cache download directly from the active player session without
     * forcing the user to back out to the Detail screen.
     */
    fun downloadActivePlayingItem() {
        val st = _uiState.value
        val plan = st.activePlan ?: return
        if (st.playingOfflineRecord != null) {
            showToast("当前正在播放本地离线文件")
            return
        }
        val srvId = plan.serverId ?: st.activeServer?.id ?: return
        val profileId = activeIsolationProfileId()
        val isEpisode = !plan.seriesId.isNullOrBlank()
        val itemId = if (isEpisode) plan.seriesId!! else plan.itemId
        val episodeId = if (isEpisode) plan.itemId else null
        val curEp = if (isEpisode) {
            st.playerSeasonEpisodes.firstOrNull { it.id == plan.itemId }
                ?: st.episodeContext.seasonEpisodes.firstOrNull { it.id == plan.itemId }
        } else {
            null
        }
        val title = if (isEpisode) {
            st.detail?.takeIf { it.id == itemId }?.title ?: plan.title.substringBefore(" · ")
        } else {
            plan.title
        }
        val subtitle = curEp?.let {
            "${formatSeasonEpisodeCode(it.seasonNumber, it.episodeNumber)} · ${it.title}"
        }
        onRequestNotificationPermissionCallback()
        val activeSourceName = plan.mediaSources.firstOrNull { it.id == plan.mediaSourceId }
            ?.name?.takeIf { it.isNotBlank() }
        val activeInitialCloudCompleted =
            lookupCloudResumeState(plan.itemId) is CloudResumeState.Completed ||
                (curEp != null && (curEp.playedPercentage ?: 0.0) >= 95.0) ||
                (!isEpisode && st.detail?.takeIf { it.id == plan.itemId }?.isPlayed == true)
        val outcome = offlineManager.enqueueOrResumeDownload(
            profileId = profileId,
            serverId = srvId,
            itemId = itemId,
            episodeId = episodeId,
            mediaSourceId = plan.mediaSourceId,
            title = title,
            subtitle = subtitle,
            posterUrl = plan.posterUrl ?: lookupPosterUrlForItem(plan.itemId, plan.seriesId),
            durationMs = plan.durationMs ?: playerEngine.state.value.durationMs.takeIf { it > 0L },
            seasonNumber = curEp?.seasonNumber,
            episodeNumber = curEp?.episodeNumber,
            initialResumePositionMs = playerEngine.currentPositionMs().coerceAtLeast(0L),
            preferredSourceName = activeSourceName,
            preferredSourceBadge = plan.videoBadge,
            initialCloudCompleted = activeInitialCloudCompleted,
        )
        when (outcome.status) {
            MobileOfflineDownloadManager.OfflineEnqueueStatus.BLOCKED ->
                showToast(outcome.message ?: "无法加入离线缓存队列", isError = true)
            MobileOfflineDownloadManager.OfflineEnqueueStatus.REPLACED_SOURCE_ENQUEUED ->
                showToast("已切换片源版本并重新加入离线缓存队列")
            MobileOfflineDownloadManager.OfflineEnqueueStatus.ALREADY_COMPLETED ->
                showToast(outcome.message ?: "当前内容已完成离线缓存")
            MobileOfflineDownloadManager.OfflineEnqueueStatus.ALREADY_ACTIVE ->
                showToast(outcome.message ?: "该条目已在离线缓存队列中")
            MobileOfflineDownloadManager.OfflineEnqueueStatus.ENQUEUED ->
                showToast(if (isEpisode) "已加入本集离线缓存队列" else "已加入影片离线缓存队列")
        }
    }

    fun switchPlaybackSource(mediaSourceId: String, bypassCellularCap: Boolean = false) {
        val plan = _uiState.value.activePlan ?: return
        if (_uiState.value.playingOfflineRecord == null && plan.mediaSourceId == mediaSourceId && !bypassCellularCap) return
        if (bypassCellularCap) {
            _uiState.value.activeServer?.id?.let { sessionCellularBypassServerIds += it }
        }
        val resumeMs = playerEngine.currentPositionMs().coerceAtLeast(0L)
        val gen = playbackGen.incrementAndGet()
        lastHandledEndedSessionId = null
        subtitleOpJob?.cancel()
        subtitleOpJob = null
        // Keep `playingOfflineRecord` intact until online resolution succeeds so a network failure
        // NEVER orphans an active offline session's progress checkpoints.
        _uiState.update { it.copy(playerLoading = true, activeSheet = null) }
        scope.launch {
            runCatchingCancellable {
                val next = sessionController.resolvePlaybackManaged(
                    itemId = plan.itemId,
                    mediaSourceId = mediaSourceId,
                    maxBitrateBps = resolveCellularMaxBitrateBps(bypassCellularCap),
                )
                val poster = next.posterUrl ?: plan.posterUrl ?: lookupPosterUrlForItem(next.itemId, next.seriesId)
                attachIsolatedLocalSubtitles(next).let { p ->
                    if (poster != null && p.posterUrl == null) p.copy(posterUrl = poster) else p
                }
            }.onSuccess { nextPlan ->
                if (playbackGen.get() != gen || _uiState.value.route !is MobileRoute.Player) {
                    sessionController.revokeDiscardedPlan(nextPlan)
                    return@launch
                }
                if (_uiState.value.playingOfflineRecord != null) {
                    checkpointActiveOfflineProgress(markStopped = true, flushIfOnline = true)
                }
                val localSubs = queryLocalSubtitlesForPlan(nextPlan)
                val switchedSrc = nextPlan.mediaSources.firstOrNull { it.id == nextPlan.mediaSourceId }
                val activeSrvId = _uiState.value.activeServer?.id
                if (switchedSrc != null && !activeSrvId.isNullOrBlank() && !_uiState.value.kidsBorrowingPersonalServer) {
                    prefsStore.saveRememberedEditionHint(
                        profileId = activeIsolationProfileId(),
                        serverId = activeSrvId,
                        itemId = nextPlan.itemId,
                        seriesId = nextPlan.seriesId,
                        mediaSourceId = switchedSrc.id,
                        mediaSourceName = switchedSrc.name,
                        mediaSourceBadge = switchedSrc.videoBadge,
                    )
                }
                _uiState.update {
                    it.copy(
                        route = MobileRoute.Player(
                            itemId = nextPlan.itemId,
                            mediaSourceId = nextPlan.mediaSourceId,
                            offlineRecordKey = null,
                        ),
                        playerLoading = false,
                        playerError = null,
                        playerErrorCanBypassCellularCap = false,
                        activePlan = nextPlan,
                        playingOfflineRecord = null,
                        playerLocalSubtitles = localSubs,
                    )
                }
                sessionController.startSession(nextPlan, resumeMs, autoPlay = true)
                showToast("已无缝切换片源版本")
            }.onFailure { err ->
                if (playbackGen.get() == gen) {
                    _uiState.update { it.copy(playerLoading = false) }
                    val canBypass = !bypassCellularCap &&
                        resolveCellularMaxBitrateBps(false) != null &&
                        isCellularBitrateCapError(
                            err = err,
                            isOnline = MobileNetworkHelper.isNetworkConnected(appContext),
                        )
                    if (canBypass) {
                        showToast(
                            err.message ?: "5G 限码下无法切换该版本",
                            isError = true,
                            actionLabel = "原画直出",
                            onAction = { switchPlaybackSource(mediaSourceId, bypassCellularCap = true) },
                        )
                    } else {
                        showToast(err.message ?: "切换片源失败", isError = true)
                    }
                }
            }
        }
    }

    fun importLocalSubtitleForActivePlayback(uri: android.net.Uri) {
        val plan = _uiState.value.activePlan ?: return
        val expectedGen = playbackGen.get()
        val profileId = activeIsolationProfileId()
        val serverId = plan.serverId ?: _uiState.value.activeServer?.id ?: "offline"
        subtitleOpJob?.cancel()
        subtitleOpJob = scope.launch {
            val res = localSubtitleStore.importFromUri(
                uri = uri,
                profileId = profileId,
                serverId = serverId,
                itemId = plan.seriesId ?: plan.itemId,
                episodeId = if (!plan.seriesId.isNullOrBlank()) plan.itemId else null,
                sourceId = plan.mediaSourceId,
            )
            if (playbackGen.get() != expectedGen ||
                _uiState.value.route !is MobileRoute.Player ||
                _uiState.value.activePlan?.itemId != plan.itemId
            ) {
                return@launch
            }
            res.onSuccess { added ->
                val resumeMs = playerEngine.currentPositionMs().coerceAtLeast(0L)
                val wasPlaying = shouldAutoPlayOnHotReload(
                    playerEngine.state.value.playWhenReady,
                    playerEngine.state.value.transport,
                )
                val updatedPlan = attachIsolatedLocalSubtitles(plan).copy(
                    rememberedSelection = buildRememberedSelectionPreservingAudio(
                        plan = plan,
                        subtitleExternalId = "local-${added.id}",
                        subtitleLabel = added.label,
                        subtitleLanguage = LocalSubtitleStore.inferSubtitleLanguage(added.label),
                    ),
                )
                val localSubs = queryLocalSubtitlesForPlan(updatedPlan)
                _uiState.update { it.copy(activePlan = updatedPlan, playerLocalSubtitles = localSubs) }
                val activeOffline = _uiState.value.playingOfflineRecord
                if (activeOffline != null) {
                    updatedPlan.rememberedSelection?.let { mem ->
                        prefsStore.saveOfflineTrackSelection(activeOffline.key, mem)
                    }
                    playerEngine.load(updatedPlan, resumeMs, autoPlay = wasPlaying)
                } else {
                    persistSubtitleSelectionMemory(
                        plan = updatedPlan,
                        externalId = "local-${added.id}",
                        label = added.label,
                        language = LocalSubtitleStore.inferSubtitleLanguage(added.label),
                    )
                    // Hot-reload inside the live cloud session without emitting a premature STOPPED
                    // on the same clientSessionId; only resolve a fresh session if already terminated.
                    if (!sessionController.reloadActivePlan(updatedPlan, resumeMs, autoPlay = wasPlaying)) {
                        runCatchingCancellable {
                            val fresh = sessionController.resolvePlaybackManaged(
                                itemId = plan.itemId,
                                mediaSourceId = plan.mediaSourceId,
                                maxBitrateBps = resolveCellularMaxBitrateBps(bypassCellularCap = false),
                            )
                            val poster = fresh.posterUrl ?: plan.posterUrl ?: lookupPosterUrlForItem(fresh.itemId, fresh.seriesId)
                            attachIsolatedLocalSubtitles(fresh).let { p ->
                                p.copy(
                                    posterUrl = p.posterUrl ?: poster,
                                    rememberedSelection = updatedPlan.rememberedSelection,
                                )
                            }
                        }.onSuccess { freshPlan ->
                            if (playbackGen.get() == expectedGen &&
                                _uiState.value.route is MobileRoute.Player &&
                                _uiState.value.activePlan?.itemId == plan.itemId
                            ) {
                                _uiState.update { it.copy(activePlan = freshPlan) }
                                sessionController.startSession(freshPlan, resumeMs, autoPlay = wasPlaying)
                            } else {
                                sessionController.revokeDiscardedPlan(freshPlan)
                            }
                        }.onFailure {
                            playerEngine.load(updatedPlan, resumeMs, autoPlay = wasPlaying)
                            showToast("本地字幕已载入，但云端进度会话重建失败，进度暂不同步", isError = true)
                            return@launch
                        }
                    }
                }
                showToast("已导入并切换至本地字幕：${added.label}")
            }.onFailure { err ->
                showToast(err.message ?: "导入字幕失败", isError = true)
            }
        }
    }

    fun searchRemoteSubtitles(language: String = "chi") {
        val st = _uiState.value
        val plan = st.activePlan ?: return
        if (st.playingOfflineRecord != null) {
            showToast("离线播放模式不支持在线字幕搜索，可从本机导入外挂字幕")
            return
        }
        if (st.kidsBorrowingPersonalServer) {
            showToast("儿童只读模式下不支持在线字幕搜索")
            return
        }
        if (!st.capabilities.supportsRemoteSubtitleSearch) {
            showToast("当前服务器协议不支持在线字幕搜索", isError = true)
            return
        }
        val expectedGen = playbackGen.get()
        subtitleOpJob?.cancel()
        _uiState.update { it.copy(remoteSubtitleSearching = true) }
        subtitleOpJob = scope.launch {
            runCatchingCancellable {
                repository.searchRemoteSubtitles(plan.itemId, language)
            }.onSuccess { list ->
                if (playbackGen.get() != expectedGen ||
                    _uiState.value.route !is MobileRoute.Player ||
                    _uiState.value.playingOfflineRecord != null
                ) {
                    return@launch
                }
                _uiState.update { it.copy(remoteSubtitleSearching = false, remoteSubtitleCandidates = list) }
                if (list.isEmpty()) showToast("未搜索到匹配的外挂字幕")
            }.onFailure { err ->
                if (playbackGen.get() == expectedGen) {
                    _uiState.update { it.copy(remoteSubtitleSearching = false) }
                    showToast(err.message ?: "搜索外挂字幕失败", isError = true)
                }
            }
        }
    }

    fun downloadAndReloadRemoteSubtitle(
        candidate: RemoteSubtitleCandidate,
        bypassCellularCap: Boolean = false,
    ) {
        val st = _uiState.value
        val plan = st.activePlan ?: return
        if (st.playingOfflineRecord != null) {
            showToast("离线播放模式不支持下载在线字幕")
            return
        }
        if (st.kidsBorrowingPersonalServer) {
            showToast("儿童只读模式下不支持下载在线字幕")
            return
        }
        if (bypassCellularCap) {
            st.activeServer?.id?.let { sessionCellularBypassServerIds += it }
        }
        val expectedGen = playbackGen.get()
        val resumeMs = playerEngine.currentPositionMs().coerceAtLeast(0L)
        val wasPlaying = shouldAutoPlayOnHotReload(
            playerEngine.state.value.playWhenReady,
            playerEngine.state.value.transport,
        )
        subtitleOpJob?.cancel()
        subtitleOpJob = scope.launch {
            runCatchingCancellable {
                repository.downloadRemoteSubtitle(plan.itemId, candidate.id)
                if (playbackGen.get() != expectedGen ||
                    _uiState.value.route !is MobileRoute.Player ||
                    _uiState.value.playingOfflineRecord != null ||
                    _uiState.value.activePlan?.itemId != plan.itemId
                ) {
                    return@runCatchingCancellable null
                }
                val reloaded = sessionController.resolvePlaybackManaged(
                    itemId = plan.itemId,
                    mediaSourceId = plan.mediaSourceId,
                    maxBitrateBps = resolveCellularMaxBitrateBps(bypassCellularCap),
                )
                val preservedPoster = reloaded.posterUrl ?: plan.posterUrl ?: lookupPosterUrlForItem(reloaded.itemId, reloaded.seriesId)
                val enriched = attachIsolatedLocalSubtitles(reloaded).let { p ->
                    if (preservedPoster != null && p.posterUrl == null) p.copy(posterUrl = preservedPoster) else p
                }
                val priorIds = plan.externalSubtitles.map { it.id }.toSet()
                val newlyAdded = enriched.externalSubtitles.firstOrNull { it.id !in priorIds }
                    ?: enriched.externalSubtitles.firstOrNull {
                        it.label.contains(candidate.name, ignoreCase = true)
                    }
                    ?: enriched.externalSubtitles.lastOrNull()
                if (newlyAdded != null) {
                    enriched.copy(
                        rememberedSelection = buildRememberedSelectionPreservingAudio(
                            plan = plan,
                            subtitleExternalId = newlyAdded.id,
                            subtitleLabel = newlyAdded.label,
                            subtitleLanguage = newlyAdded.language,
                        ),
                    )
                } else {
                    enriched
                }
            }.onSuccess { reloaded ->
                if (reloaded == null) return@launch
                if (playbackGen.get() != expectedGen ||
                    _uiState.value.route !is MobileRoute.Player ||
                    _uiState.value.playingOfflineRecord != null ||
                    _uiState.value.activePlan?.itemId != plan.itemId
                ) {
                    sessionController.revokeDiscardedPlan(reloaded)
                    return@launch
                }
                _uiState.update { it.copy(activePlan = reloaded) }
                sessionController.startSession(reloaded, resumeMs, autoPlay = wasPlaying)
                reloaded.rememberedSelection?.let { mem ->
                    persistSubtitleSelectionMemory(
                        plan = reloaded,
                        externalId = mem.subtitleExternalId,
                        label = mem.subtitleLabel,
                        language = mem.subtitleLanguage,
                    )
                }
                showToast("已下载并切换至字幕：${candidate.name}")
            }.onFailure { err ->
                if (playbackGen.get() == expectedGen) {
                    val canBypass = !bypassCellularCap &&
                        resolveCellularMaxBitrateBps(false) != null &&
                        isCellularBitrateCapError(
                            err = err,
                            isOnline = MobileNetworkHelper.isNetworkConnected(appContext),
                        )
                    if (canBypass) {
                        showToast(
                            err.message ?: "字幕已下载，5G 限码下重载失败",
                            isError = true,
                            actionLabel = "原画直出",
                            onAction = { downloadAndReloadRemoteSubtitle(candidate, bypassCellularCap = true) },
                        )
                    } else {
                        showToast(err.message ?: "下载字幕失败", isError = true)
                    }
                }
            }
        }
    }

    fun triggerIntroSkip(targetPositionMs: Long, isAutomatic: Boolean) {
        suppressedOfflineProgressRecordKey = null
        val prevMs = playerEngine.currentPositionMs().coerceAtLeast(0L)
        playerEngine.seekTo(targetPositionMs)
        sessionController.reportSeeked(targetPositionMs, isPaused = !playerEngine.state.value.playWhenReady)
        checkpointOfflineInteraction(targetPositionMs)
        if (isAutomatic) {
            _uiState.update { it.copy(lastIntroSkipPositionMs = prevMs) }
            introUndoClearJob?.cancel()
            introUndoClearJob = scope.launch {
                delay(5_500L)
                _uiState.update { it.copy(lastIntroSkipPositionMs = null) }
            }
        } else {
            _uiState.update { it.copy(lastIntroSkipPositionMs = null) }
            showToast("已跳过片头")
        }
    }

    fun undoIntroSkip() {
        suppressedOfflineProgressRecordKey = null
        val prevMs = _uiState.value.lastIntroSkipPositionMs ?: return
        introUndoClearJob?.cancel()
        introUndoClearJob = null
        _uiState.update { it.copy(lastIntroSkipPositionMs = null) }
        playerEngine.seekTo(prevMs)
        sessionController.reportSeeked(prevMs, isPaused = !playerEngine.state.value.playWhenReady)
        checkpointOfflineInteraction(prevMs)
        showToast("已撤销跳过，回到 ${formatMobileTimeMs(prevMs)}")
    }

    fun removeLocalSubtitleForActivePlayback(attachmentId: String) {
        val plan = _uiState.value.activePlan ?: return
        val removedExternalId = "local-$attachmentId"
        localSubtitleStore.remove(attachmentId)
        val remaining = queryLocalSubtitlesForPlan(plan)
        val resumeMs = playerEngine.currentPositionMs().coerceAtLeast(0L)
        val wasPlaying = shouldAutoPlayOnHotReload(
            playerEngine.state.value.playWhenReady,
            playerEngine.state.value.transport,
        )
        val curMem = plan.rememberedSelection
        val cleanedMem = if (curMem != null &&
            io.github.luissuarez.frama.player.normalizeSubtitleExternalId(curMem.subtitleExternalId) == removedExternalId
        ) {
            curMem.copy(
                subtitleMode = null,
                subtitleLanguage = null,
                subtitleLabel = null,
                subtitleCodec = null,
                subtitleTrackIndex = null,
                subtitleExternalId = null,
            )
        } else {
            curMem
        }
        val offlineRecNow = _uiState.value.playingOfflineRecord
        if (offlineRecNow != null) {
            if (cleanedMem !== curMem && cleanedMem != null) {
                prefsStore.saveOfflineTrackSelection(offlineRecNow.key, cleanedMem)
            }
        } else if (cleanedMem !== curMem &&
            !_uiState.value.kidsBorrowingPersonalServer &&
            _uiState.value.activeServer != null
        ) {
            // Clear stale Rust SQLite subtitle memory pointing at the deleted local file while
            // leaving remembered audio track & media source untouched.
            scope.launch {
                runCatchingCancellable {
                    repository.savePlaybackSelection(
                        PlaybackSelectionMemoryInput(
                            itemId = plan.itemId,
                            seriesId = plan.seriesId,
                            updateSubtitle = true,
                            subtitleMode = null,
                            subtitleLanguage = null,
                            subtitleLabel = null,
                            subtitleCodec = null,
                            subtitleTrackIndex = null,
                            subtitleExternalId = null,
                        ),
                    )
                }
            }
        }
        val stripped = plan.copy(
            externalSubtitles = plan.externalSubtitles.filterNot { it.id == removedExternalId },
            rememberedSelection = cleanedMem,
        )
        _uiState.update { it.copy(activePlan = stripped, playerLocalSubtitles = remaining) }
        if (_uiState.value.playingOfflineRecord != null) {
            playerEngine.load(stripped, resumeMs, autoPlay = wasPlaying)
        } else if (!sessionController.reloadActivePlan(stripped, resumeMs, autoPlay = wasPlaying)) {
            val expectedGen = playbackGen.get()
            subtitleOpJob?.cancel()
            subtitleOpJob = scope.launch {
                runCatchingCancellable {
                    val fresh = sessionController.resolvePlaybackManaged(
                        itemId = plan.itemId,
                        mediaSourceId = plan.mediaSourceId,
                        maxBitrateBps = resolveCellularMaxBitrateBps(bypassCellularCap = false),
                    )
                    val poster = fresh.posterUrl ?: plan.posterUrl ?: lookupPosterUrlForItem(fresh.itemId, fresh.seriesId)
                    attachIsolatedLocalSubtitles(fresh).let { p ->
                        p.copy(
                            posterUrl = p.posterUrl ?: poster,
                            rememberedSelection = cleanedMem,
                        )
                    }
                }.onSuccess { freshPlan ->
                    if (playbackGen.get() == expectedGen &&
                        _uiState.value.route is MobileRoute.Player &&
                        _uiState.value.activePlan?.itemId == plan.itemId
                    ) {
                        _uiState.update { it.copy(activePlan = freshPlan) }
                        sessionController.startSession(freshPlan, resumeMs, autoPlay = wasPlaying)
                    } else {
                        sessionController.revokeDiscardedPlan(freshPlan)
                    }
                }.onFailure {
                    playerEngine.load(stripped, resumeMs, autoPlay = wasPlaying)
                    showToast("已移除本地字幕，但云端进度会话重建失败，进度暂不同步", isError = true)
                    return@launch
                }
            }
        }
        showToast("已移除本地字幕")
    }

    fun toggleAudioOnlyMode() {
        autoEnteredAudioOnlyFromBackground = false
        val next = !_uiState.value.audioOnlyMode
        if (next) {
            onRequestNotificationPermissionCallback()
        }
        _uiState.update { it.copy(audioOnlyMode = next) }
        playerEngine.setVideoTrackDisabled(next)
        showToast(if (next) "已切至仅音频听剧（画面已暂停省电）" else "已恢复视频画面")
    }

    fun toggleScreenLock() {
        val next = !_uiState.value.screenLocked
        _uiState.update { it.copy(screenLocked = next, activeSheet = if (next) null else it.activeSheet) }
    }

    fun setAspectMode(mode: VideoAspectMode) {
        _uiState.update { it.copy(aspectMode = mode) }
        prefsStore.updateSettings { it.copy(defaultAspectMode = mode) }
        playerEngine.setVideoAspectMode(mode)
    }

    fun setSleepTimer(preset: SleepTimerPreset) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        val mins = preset.durationMinutes
        _sleepTimerRemainingSec.value = mins?.times(60)
        _uiState.update { it.copy(sleepTimerPreset = preset) }
        if (mins != null && mins > 0) {
            val deadlineElapsedMs = SystemClock.elapsedRealtime() + mins * 60_000L
            sleepTimerJob = scope.launch {
                while (true) {
                    val remainMs = deadlineElapsedMs - SystemClock.elapsedRealtime()
                    if (remainMs <= 0L) break
                    _sleepTimerRemainingSec.value = ((remainMs + 999L) / 1_000L).toInt().coerceAtLeast(1)
                    delay(minOf(1_000L, remainMs).coerceAtLeast(100L))
                }
                _sleepTimerRemainingSec.value = null
                val stNow = _uiState.value
                val wasAudioOnly = stNow.audioOnlyMode
                _uiState.update {
                    it.copy(
                        sleepTimerPreset = SleepTimerPreset.OFF,
                    )
                }
                if (wasAudioOnly) {
                    // Cleanly tear down background audio session, report final STOPPED (online/offline),
                    // release ExoPlayer & FramaMediaPlaybackService, AND exit MobileRoute.Player so
                    // waking up next morning NEVER lands on a black dead player with `player == null`.
                    exitPlayer()
                } else {
                    playerEngine.pause()
                    if (stNow.playingOfflineRecord != null) {
                        checkpointActiveOfflineProgress(markStopped = true, flushIfOnline = true)
                    } else {
                        sessionController.reportPaused(isPaused = true)
                    }
                }
                showToast("定时关闭已触发，已停止播放并保存进度")
            }
        }
    }

    /**
     * Unified seek entry point for seek bar, ±10s buttons, double-tap, horizontal swipe gesture,
     * and PiP rewind/forward controls. Automatically rebuilds a fresh online `clientSessionId` /
     * `PlaySessionId` when seeking back out of a naturally ended (`STOPPED`) online session so
     * HLS transcode streams never 404 and subsequent heartbeats/STOPPED checkpoints remain alive.
     */
    fun seekActivePlayback(targetPositionMs: Long) {
        val st = _uiState.value
        val pState = playerEngine.state.value
        val dur = pState.durationMs.takeIf { it > 0L }
            ?: st.activePlan?.durationMs?.takeIf { it > 0L }
            ?: Long.MAX_VALUE
        val clamped = targetPositionMs.coerceIn(0L, dur)
        if (st.meteredPlaybackPauseNotice) {
            // PiP ±10s or external scrub during the 5G pause gate must downscale first instead of
            // triggering high-bitrate 4K HTTP Range pre-buffering over cellular!
            resumePlaybackWithCellularCap(overrideResumeMs = clamped)
            return
        }
        val isOffline = st.playingOfflineRecord != null
        val wasEnded = pState.transport == TransportState.ENDED
        if (wasEnded) {
            lastHandledEndedSessionId = null
        }
        if (shouldRebuildOnlineSessionOnSeekOrResume(
                isOffline = isOffline,
                isSessionTerminated = sessionController.isSessionTerminated(),
                transport = pState.transport,
            )
        ) {
            lastHandledEndedSessionId = null
            val targetItemId = st.activePlan?.itemId ?: (st.route as? MobileRoute.Player)?.itemId
            val targetSourceId = st.activePlan?.mediaSourceId ?: (st.route as? MobileRoute.Player)?.mediaSourceId
            if (!targetItemId.isNullOrBlank()) {
                playItem(
                    itemId = targetItemId,
                    mediaSourceId = targetSourceId,
                    startFromBeginning = clamped <= 1_000L,
                    preferOfflineCache = false,
                    overrideResumePositionMs = clamped,
                )
                return
            }
        }
        suppressedOfflineProgressRecordKey = null
        playerEngine.seekTo(clamped)
        if (wasEnded && isOffline) {
            playerEngine.play()
        }
        if (isOffline && progressReportJob?.isActive != true) {
            startPeriodicProgressReporter()
        }
        sessionController.reportSeeked(clamped, isPaused = !pState.playWhenReady && !wasEnded)
        checkpointOfflineInteraction(clamped)
    }

    /**
     * Toggle play/pause with automatic self-healing if the underlying Media3 player was ever
     * released into IDLE while still on `MobileRoute.Player`.
     */
    fun toggleOrResumeActivePlayback() {
        val pState = playerEngine.state.value
        if (pState.transport == TransportState.ENDED) {
            // One-tap replay from 00:00 when naturally ended.
            lastHandledEndedSessionId = null
            suppressedOfflineProgressRecordKey = null
            val st = _uiState.value
            val offlineRec = st.playingOfflineRecord
            if (offlineRec != null) {
                playerEngine.seekTo(0L)
                playerEngine.play()
                if (progressReportJob?.isActive != true) {
                    startPeriodicProgressReporter()
                }
                checkpointOfflineInteraction(0L)
                return
            }
            if (sessionController.isSessionTerminated()) {
                val targetItemId = st.activePlan?.itemId ?: (st.route as? MobileRoute.Player)?.itemId
                val targetSourceId = st.activePlan?.mediaSourceId ?: (st.route as? MobileRoute.Player)?.mediaSourceId
                if (!targetItemId.isNullOrBlank()) {
                    // Re-register a fresh clientSessionId / PlaySessionId so replay heartbeats,
                    // pause/seek reports, exit STOPPED checkpoints, and HLS transcode sessions work.
                    playItem(
                        itemId = targetItemId,
                        mediaSourceId = targetSourceId,
                        startFromBeginning = true,
                        preferOfflineCache = false,
                    )
                    return
                }
            }
            playerEngine.seekTo(0L)
            playerEngine.play()
            sessionController.reportSeeked(0L, isPaused = false)
            return
        }
        if (pState.playWhenReady && pState.transport != TransportState.IDLE) {
            playerEngine.pause()
            sessionController.reportPaused(true)
            checkpointOfflineInteraction()
            return
        }
        suppressedOfflineProgressRecordKey = null
        val stResume = _uiState.value
        if (stResume.meteredPlaybackPauseNotice) {
            resumePlaybackWithCellularCap()
            return
        }
        val isOfflineResume = stResume.playingOfflineRecord != null
        if (pState.transport == TransportState.IDLE) {
            val offlineRec = stResume.playingOfflineRecord
            if (offlineRec != null) {
                playOfflineRecord(offlineRec)
                return
            }
            val route = stResume.route as? MobileRoute.Player
            if (route != null) {
                playItem(route.itemId, route.mediaSourceId)
                return
            }
        }
        if (!stResume.playerLoading &&
            shouldRebuildOnlineSessionOnSeekOrResume(
                isOffline = isOfflineResume,
                isSessionTerminated = sessionController.isSessionTerminated(),
                transport = pState.transport,
            )
        ) {
            val targetItemId = stResume.activePlan?.itemId ?: (stResume.route as? MobileRoute.Player)?.itemId
            val targetSourceId = stResume.activePlan?.mediaSourceId ?: (stResume.route as? MobileRoute.Player)?.mediaSourceId
            if (!targetItemId.isNullOrBlank()) {
                val pos = playerEngine.currentPositionMs().coerceAtLeast(0L)
                playItem(
                    itemId = targetItemId,
                    mediaSourceId = targetSourceId,
                    startFromBeginning = pos <= 1_000L,
                    preferOfflineCache = false,
                    overrideResumePositionMs = pos,
                )
                return
            }
        }
        playerEngine.play()
        if (isOfflineResume && progressReportJob?.isActive != true) {
            startPeriodicProgressReporter()
        }
        sessionController.reportPaused(false)
        checkpointOfflineInteraction()
    }

    fun saveCustomSkipPreference(introEndSec: Int?, outroDurationSec: Int?) {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童只读模式下已锁定自定义片头/片尾设置", isError = true)
            return
        }
        val plan = _uiState.value.activePlan ?: return
        val seriesId = plan.seriesId ?: _uiState.value.episodeContext.seriesId
        if (seriesId.isNullOrBlank()) {
            showToast("当前影片不支持剧集级跳过设置")
            return
        }
        val introMs = introEndSec?.takeIf { it > 0 }?.times(1_000L)
        val outroDurMs = outroDurationSec?.takeIf { it > 0 }?.times(1_000L)
        val durMs = playerEngine.state.value.durationMs.takeIf { it > 0L } ?: plan.durationMs
        _uiState.update { st ->
            val cur = st.activePlan ?: return@update st
            val nextIntroStart = if (introMs != null) 0L else cur.chapterIntroStartMs
            val nextIntroEnd = introMs ?: cur.chapterIntroEndMs
            val nextOutroStart = when {
                outroDurMs != null && durMs != null && durMs > outroDurMs + 5_000L -> durMs - outroDurMs
                outroDurMs != null -> null
                else -> cur.chapterOutroStartMs
            }
            st.copy(
                activePlan = cur.copy(
                    introStartMs = nextIntroStart,
                    introEndMs = nextIntroEnd,
                    outroStartMs = nextOutroStart,
                    customIntroEndMs = introMs,
                    customOutroDurationMs = outroDurMs,
                ),
            )
        }
        scope.launch {
            runCatchingCancellable {
                repository.saveSeriesSkipPreference(
                    seriesId = seriesId,
                    introEndMs = introMs,
                    outroDurationMs = outroDurMs,
                )
            }.onSuccess {
                showToast("已保存本剧片头/片尾跳过时长")
            }.onFailure { err ->
                showToast(err.message ?: "保存跳过时长失败", isError = true)
            }
        }
    }

    fun playEpisodePreservingOnlineEdition(episodeId: String, startFromBeginning: Boolean = false) {
        val st = _uiState.value
        val plan = st.activePlan
        val offlineRec = st.playingOfflineRecord
        val (prefName, prefBadge) = when {
            offlineRec != null -> offlineRec.mediaSourceName to offlineRec.videoBadge
            plan != null && plan.mediaSources.size > 1 -> {
                val activeEdition = plan.mediaSources.firstOrNull { it.id == plan.mediaSourceId }
                activeEdition?.name to activeEdition?.videoBadge
            }
            else -> null to null
        }
        playItem(
            itemId = episodeId,
            startFromBeginning = startFromBeginning,
            preferredSourceName = prefName,
            preferredSourceBadge = prefBadge,
        )
    }

    fun handlePlaybackEnded() {
        val st = _uiState.value
        val offlineRec = st.playingOfflineRecord
        if (offlineRec != null) {
            // Immediately finalize completed offline episode progress + enqueue Stopped sync
            // BEFORE auto-advancing or stopping for sleep timer.
            checkpointActiveOfflineProgress(
                markStopped = true,
                flushIfOnline = true,
                forceCompleted = true,
            )
        }
        if (st.sleepTimerPreset.stopAtEpisodeEnd) {
            setSleepTimer(SleepTimerPreset.OFF)
            if (st.audioOnlyMode) {
                // Report final STOPPED, release ExoPlayer + FramaMediaPlaybackService, and exit
                // MobileRoute.Player so bedside audio listening never stays resident overnight.
                exitPlayer()
            } else if (offlineRec == null) {
                sessionController.finishSession(releaseEngine = false)
            }
            showToast("本集已播完，按定时设置自动停止")
            return
        }
        if (!st.corePrefs.autoPlayNextEpisode) {
            if (st.audioOnlyMode) {
                exitPlayer()
            } else if (offlineRec == null) {
                sessionController.finishSession(releaseEngine = false)
            }
            return
        }
        if (offlineRec != null) {
            // Auto-advance to the next completed cached episode using numeric (season, episode)
            // ordering (never lexicographical S1E1 -> S1E10 -> S1E2); fall back seamlessly to the
            // online nextEpisode when connected so cached episodes never dead-end binge-watching.
            if (!offlineRec.episodeId.isNullOrBlank()) {
                val siblings = sortOfflineEpisodeRecords(
                    offlineManager.recordsForProfile(offlineRec.profileId).filter {
                        it.serverId == offlineRec.serverId &&
                            it.itemId == offlineRec.itemId &&
                            it.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED &&
                            !it.episodeId.isNullOrBlank()
                    },
                )
                val idx = siblings.indexOfFirst { it.key == offlineRec.key }
                val nextOffline = if (idx >= 0 && idx + 1 < siblings.size) siblings[idx + 1] else null
                if (nextOffline != null) {
                    if (st.audioOnlyMode) {
                        MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(true)
                    }
                    playOfflineRecord(nextOffline, startFromBeginning = true)
                    showToast("正在连播已缓存下一集：${nextOffline.subtitle ?: nextOffline.title}")
                    return
                }
            }
            val onlineNext = st.episodeContext.nextEpisode
            if (onlineNext != null &&
                st.activeServer != null &&
                st.activeServer.id == offlineRec.serverId &&
                MobileNetworkHelper.isNetworkConnected(appContext)
            ) {
                if (st.audioOnlyMode) {
                    MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(true)
                }
                playEpisodePreservingOnlineEdition(onlineNext.id, startFromBeginning = true)
                showToast("正在连播下一集：${onlineNext.title}")
                return
            }
            // No next episode available for offline playback (standalone movie / season finale / offline):
            // tear down background audio session so FGS does not stay resident overnight.
            if (st.audioOnlyMode) {
                exitPlayer()
            }
            return
        }
        val nextEp = st.episodeContext.nextEpisode
        if (nextEp != null) {
            if (st.audioOnlyMode) {
                MobilePlaybackServiceBridge.setKeepAliveForAudioTransition(true)
            }
            playEpisodePreservingOnlineEdition(nextEp.id)
            showToast("正在连播下一集：${nextEp.title}")
            return
        }
        // Natural end of standalone movie or final episode with no next episode:
        // always finalize online STOPPED and release background audio service if active.
        if (st.audioOnlyMode) {
            exitPlayer()
        } else {
            sessionController.finishSession(releaseEngine = false)
        }
    }

    fun saveTrackMemory(audioTrackId: String? = null, subtitleTrackId: String? = null, subtitleOff: Boolean = false) {
        val st = _uiState.value
        val plan = st.activePlan ?: return
        val catalog = playerEngine.tracks.value
        val audio = audioTrackId?.let { id -> catalog.audioTracks.firstOrNull { it.id == id } }
        val sub = subtitleTrackId?.let { id -> catalog.subtitleTracks.firstOrNull { it.id == id } }
        val offlineRec = st.playingOfflineRecord
        if (offlineRec != null) {
            val prev = prefsStore.getOfflineTrackSelection(offlineRec.key) ?: plan.rememberedSelection
            val updatedMem = RememberedTrackSelection(
                exactSourceMatch = true,
                audioLanguage = if (audio != null) audio.language else prev?.audioLanguage,
                audioLabel = if (audio != null) audio.label else prev?.audioLabel,
                audioCodec = if (audio != null) audio.codec else prev?.audioCodec,
                audioTrackIndex = if (audio != null) audio.streamIndex else prev?.audioTrackIndex,
                subtitleMode = when {
                    subtitleOff -> "off"
                    sub != null -> "track"
                    else -> prev?.subtitleMode
                },
                subtitleLanguage = when {
                    subtitleOff -> null
                    sub != null -> sub.language
                    else -> prev?.subtitleLanguage
                },
                subtitleLabel = when {
                    subtitleOff -> null
                    sub != null -> sub.label
                    else -> prev?.subtitleLabel
                },
                subtitleCodec = when {
                    subtitleOff -> null
                    sub != null -> sub.codec
                    else -> prev?.subtitleCodec
                },
                subtitleTrackIndex = when {
                    subtitleOff -> null
                    sub != null -> sub.streamIndex
                    else -> prev?.subtitleTrackIndex
                },
                subtitleExternalId = when {
                    subtitleOff -> null
                    sub != null -> io.github.luissuarez.frama.player.normalizeSubtitleExternalId(sub.formatId)
                    else -> prev?.subtitleExternalId
                },
            )
            prefsStore.saveOfflineTrackSelection(offlineRec.key, updatedMem)
            return
        }
        if (st.activeServer == null || st.kidsBorrowingPersonalServer) return
        scope.launch {
            runCatchingCancellable {
                repository.savePlaybackSelection(
                    PlaybackSelectionMemoryInput(
                        itemId = plan.itemId,
                        seriesId = plan.seriesId,
                        updateAudio = audio != null,
                        audioLanguage = audio?.language,
                        audioLabel = audio?.label,
                        audioCodec = audio?.codec,
                        audioTrackIndex = audio?.streamIndex,
                        updateSubtitle = subtitleOff || sub != null,
                        subtitleMode = if (subtitleOff) "off" else if (sub != null) "track" else null,
                        subtitleLanguage = sub?.language,
                        subtitleLabel = sub?.label,
                        subtitleCodec = sub?.codec,
                        subtitleTrackIndex = sub?.streamIndex,
                        subtitleExternalId = io.github.luissuarez.frama.player.normalizeSubtitleExternalId(sub?.formatId),
                    ),
                )
            }
        }
    }

    fun ensurePlayerSeasonsLoaded() {
        val st = _uiState.value
        val offlineRec = st.playingOfflineRecord
        if (offlineRec != null && st.activeServer?.id != offlineRec.serverId) {
            // Never query a different active server with an offline record's seriesId (prevents cross-server ID collisions).
            return
        }
        val seriesId = st.activePlan?.seriesId
            ?: st.episodeContext.seriesId
            ?: return
        if (st.playerSeasons.isNotEmpty()) {
            val curSeason = st.playerSelectedSeasonId
                ?: st.playerSeasons.firstOrNull()?.id
            if (st.playerSeasonEpisodes.isEmpty() && curSeason != null) {
                selectPlayerSeason(curSeason)
            }
            return
        }
        val expectedPlaybackGen = playbackGen.get()
        val gen = playerSeasonGen.incrementAndGet()
        scope.launch {
            runCatchingCancellable { repository.getSeasons(seriesId) }.onSuccess { seasons ->
                if (playbackGen.get() != expectedPlaybackGen || playerSeasonGen.get() != gen) return@launch
                val curSeason = _uiState.value.playerSelectedSeasonId ?: seasons.firstOrNull()?.id
                val needsEpisodes = _uiState.value.playerSeasonEpisodes.isEmpty() && curSeason != null
                _uiState.update {
                    it.copy(
                        playerSeasons = seasons,
                        playerSelectedSeasonId = curSeason,
                    )
                }
                if (needsEpisodes) {
                    selectPlayerSeason(curSeason!!)
                }
            }
        }
    }

    fun selectPlayerSeason(seasonId: String) {
        val st = _uiState.value
        val offlineRec = st.playingOfflineRecord
        if (offlineRec != null && st.activeServer?.id != offlineRec.serverId) {
            return
        }
        val seriesId = st.activePlan?.seriesId
            ?: st.episodeContext.seriesId
            ?: return
        val expectedPlaybackGen = playbackGen.get()
        val gen = playerSeasonGen.incrementAndGet()
        _uiState.update {
            it.copy(
                playerSelectedSeasonId = seasonId,
                playerSeasonEpisodes = emptyList(),
                playerSeasonEpisodesLoading = true,
                playerSeasonEpisodesError = null,
            )
        }
        scope.launch {
            runCatchingCancellable { repository.getEpisodes(seriesId, seasonId) }.onSuccess { eps ->
                if (playbackGen.get() == expectedPlaybackGen && playerSeasonGen.get() == gen) {
                    val safeEps = if (_uiState.value.kidsBorrowingPersonalServer) {
                        eps.map(::sanitizeEpisodeForKidsBorrow)
                    } else {
                        eps
                    }
                    _uiState.update {
                        it.copy(
                            playerSeasonEpisodesLoading = false,
                            playerSeasonEpisodes = safeEps,
                            playerSeasonEpisodesError = null,
                        )
                    }
                }
            }.onFailure { err ->
                if (playbackGen.get() == expectedPlaybackGen && playerSeasonGen.get() == gen) {
                    _uiState.update {
                        it.copy(
                            playerSeasonEpisodesLoading = false,
                            playerSeasonEpisodesError = redactSensitiveText(err.message ?: "分集加载失败"),
                        )
                    }
                }
            }
        }
    }

    fun setPipState(inPip: Boolean) {
        _uiState.update { it.copy(isInPipMode = inPip, activeSheet = if (inPip) null else it.activeSheet) }
    }

    fun exitPlayer() {
        // Disable auto-PiP synchronously BEFORE tearing down player so leaving the app right after
        // closing the player can never pull Detail/Home into PiP.
        onPlaybackExitSyncCallback()
        autoEnteredAudioOnlyFromBackground = false
        sessionCellularBypassServerIds.clear()
        playbackGen.incrementAndGet()
        playerSeasonGen.incrementAndGet()
        subtitleOpJob?.cancel()
        subtitleOpJob = null
        introUndoClearJob?.cancel()
        introUndoClearJob = null
        progressReportJob?.cancel()
        progressReportJob = null
        sleepTimerJob?.cancel()
        sleepTimerJob = null

        val offlineRec = _uiState.value.playingOfflineRecord
        val offlineFinalizeJob: Job? = if (offlineRec != null) {
            val job = checkpointActiveOfflineProgress(markStopped = true, flushIfOnline = true)
            suppressedOfflineProgressRecordKey = null
            playerEngine.release()
            job
        } else {
            suppressedOfflineProgressRecordKey = null
            sessionController.finishSession(releaseEngine = true)
            null
        }

        val stack = _uiState.value.backStack
        val target = stack.lastOrNull() ?: MobileRoute.Tab(MobileTopTab.HOME)
        val restoredPrefsAfterKidsSession = savedPersonalCorePrefsBeforeKidsSession
        savedPersonalCorePrefsBeforeKidsSession = null
        if (restoredPrefsAfterKidsSession != null) {
            playerEngine.setBufferPreset(restoredPrefsAfterKidsSession.defaultBufferPreset)
            playerEngine.applySubtitleAppearance(restoredPrefsAfterKidsSession.subtitleAppearance)
            playerEngine.setAssLibassEnabled(restoredPrefsAfterKidsSession.enableAssLibass)
        }
        _sleepTimerRemainingSec.value = null
        _uiState.update {
            it.copy(
                route = target,
                backStack = if (stack.isNotEmpty()) stack.dropLast(1) else emptyList(),
                activeSheet = null,
                activePlan = null,
                playingOfflineRecord = null,
                playerLoading = false,
                playerError = null,
                playerErrorCanBypassCellularCap = false,
                meteredPlaybackPauseNotice = false,
                remoteSubtitleCandidates = emptyList(),
                remoteSubtitleSearching = false,
                audioOnlyMode = false,
                screenLocked = false,
                sleepTimerPreset = SleepTimerPreset.OFF,
                lastIntroSkipPositionMs = null,
                corePrefs = restoredPrefsAfterKidsSession ?: it.corePrefs,
            )
        }
        val expectedProfileGen = profileGen.get()
        val expectedServerGen = serverSwitchGen.get()
        scope.launch {
            if (offlineFinalizeJob != null) {
                kotlinx.coroutines.withTimeoutOrNull(1_500L) { offlineFinalizeJob.join() }
            } else {
                sessionController.awaitFinalization(1_500L)
            }
            // Guard against cross-profile / cross-server / post-navigation races (e.g. clicking a
            // cast avatar from portrait companion player or switching servers right after exit).
            if (profileGen.get() != expectedProfileGen || serverSwitchGen.get() != expectedServerGen) {
                return@launch
            }
            val currentRoute = _uiState.value.route
            if (currentRoute != target) {
                return@launch
            }
            if (target is MobileRoute.Detail) {
                loadDetail(target.itemId)
            } else if (target is MobileRoute.Tab && target.tab == MobileTopTab.HOME) {
                loadHome(silent = true)
            }
        }
    }

    // ======================== Server, Profile & Multi-Device ========================

    suspend fun addAndLoginServer(
        request: ServerLoginRequest,
        extraEndpointUrls: List<String> = emptyList(),
        matchedImportHint: ImportedServerHint? = null,
    ): Result<ServerProfile> = runCatchingCancellable {
        // Mobile strictly strips per-server proxy: always follows system network stack.
        val sanitized = request.copy(proxyUrl = null)
        // If Kids Mode is currently borrowing the Personal server in read-only mode, switch to the
        // dedicated Kids profile and disable borrow mode FIRST so the new Kids server is strictly
        // stored inside the isolated Kids profile and NEVER leaks into Personal Space.
        if (_uiState.value.kidsModeActive && _uiState.value.kidsBorrowingPersonalServer) {
            val all = repository.listProfiles()
            val kidsProf = all.firstOrNull(::isKidsProfile) ?: repository.createProfile(KIDS_PROFILE_NAME)
            prefsStore.setKidsProfileId(kidsProf.id)
            repository.exitKidsReadonlyBorrow(kidsProf.id)
            val refreshedPrefs = runCatchingCancellable { repository.getAppPreferences() }
                .getOrDefault(_uiState.value.corePrefs)
            _uiState.update {
                it.copy(
                    kidsBorrowingPersonalServer = false,
                    activeProfile = kidsProf,
                    corePrefs = refreshedPrefs,
                )
            }
            playerEngine.setBufferPreset(refreshedPrefs.defaultBufferPreset)
            playerEngine.applySubtitleAppearance(refreshedPrefs.subtitleAppearance)
            playerEngine.setAssLibassEnabled(refreshedPrefs.enableAssLibass)
        }
        val profile = repository.addAndLoginServer(sanitized)
        // Verify that `matchedImportHint` genuinely matches the logged-in server BEFORE attaching
        // secondary routes or removing it from the persistent migration queue (prevents cross-server
        // route pollution if the user switched protocols or picked a different Plex/LAN server).
        val verifiedMatchedHint = matchedImportHint?.takeIf { hint ->
            matchesImportedServerHint(hint = hint, request = sanitized, connectedServer = profile)
        }
        val extraRoutes = if (verifiedMatchedHint != null || matchedImportHint == null) {
            extractSecondaryImportEndpointUrls(
                primaryUrl = profile.baseUrl,
                candidateUrls = extraEndpointUrls,
            )
        } else {
            emptyList()
        }
        extraRoutes.forEachIndexed { idx, routeUrl ->
            runCatchingCancellable {
                repository.addServerEndpoint(
                    serverId = profile.id,
                    label = "导入备用线路 ${idx + 1}",
                    rawUrl = routeUrl,
                )
            }
        }
        val prevPending = _uiState.value.importedPendingServers
        val remainingPending = removeLoggedInImportHint(
            pending = prevPending,
            loggedInRequest = sanitized,
            matchedHint = verifiedMatchedHint,
        )
        refreshServersAndReload(profile)
        if (remainingPending.size != prevPending.size) {
            prefsStore.saveImportedPendingServers(activeIsolationProfileId(), remainingPending)
            _uiState.update {
                it.copy(
                    importedPendingServers = remainingPending,
                    activeSheet = if (remainingPending.isNotEmpty() && verifiedMatchedHint != null) {
                        MobileSheet.CONFIG_TRANSFER
                    } else {
                        it.activeSheet
                    },
                )
            }
            if (remainingPending.isNotEmpty() && verifiedMatchedHint != null) {
                showToast("已连接 ${profile.name}，还可继续登录其余 ${remainingPending.size} 台导入服务器")
            }
        }
        profile
    }

    fun dismissCurrentUpdateVersion() {
        val ver = _uiState.value.updateInfo?.latestVersion?.trim()?.takeIf { it.isNotEmpty() } ?: return
        scope.launch {
            runCatchingCancellable { repository.dismissAppUpdate(ver) }
            _uiState.update { st ->
                st.copy(
                    updateInfo = st.updateInfo?.copy(hasUpdate = false, isDismissed = true),
                    activeSheet = if (st.activeSheet == MobileSheet.OTA_UPDATE) null else st.activeSheet,
                )
            }
            showToast("已忽略 v$ver 更新提示")
        }
    }

    suspend fun verifyServer(url: String, kind: ServerKind) = runCatchingCancellable {
        repository.verifyServer(url, kind, proxyUrl = null)
    }

    suspend fun startPlexOAuth(): Result<PlexPinInfo> = runCatchingCancellable {
        repository.startPlexPinAuth(proxyUrl = null)
    }

    fun startPollingPlexOAuth(
        pinId: Long,
        onConnected: (ServerProfile) -> Unit,
        onMultipleServersDiscovered: ((token: String, servers: List<PlexDiscoveredServer>) -> Unit)? = null,
        onError: (String) -> Unit,
        extraEndpointUrls: List<String> = emptyList(),
        matchedImportHint: ImportedServerHint? = null,
    ) {
        plexPollJob?.cancel()
        plexPollJob = scope.launch {
            repeat(60) {
                delay(2_000L)
                val token = runCatchingCancellable { repository.pollPlexPinAuth(pinId, proxyUrl = null) }.getOrNull()
                if (!token.isNullOrBlank()) {
                    val discovered: List<PlexDiscoveredServer> = runCatchingCancellable {
                        repository.discoverPlexServers(token)
                    }.getOrDefault(emptyList())
                    if (discovered.isEmpty()) {
                        onError("Plex 授权成功，但未发现可用媒体服务器")
                        return@launch
                    }
                    if (discovered.size > 1 && onMultipleServersDiscovered != null) {
                        onMultipleServersDiscovered(token, discovered)
                        return@launch
                    }
                    val target = discovered.first()
                    connectDiscoveredPlexServer(
                        token = token,
                        server = target,
                        onConnected = onConnected,
                        onError = onError,
                        extraEndpointUrls = extraEndpointUrls,
                        matchedImportHint = matchedImportHint,
                    )
                    return@launch
                }
            }
            onError("Plex 浏览器授权超时，请重新发起")
        }
    }

    fun connectDiscoveredPlexServer(
        token: String,
        server: PlexDiscoveredServer,
        onConnected: (ServerProfile) -> Unit,
        onError: (String) -> Unit,
        extraEndpointUrls: List<String> = emptyList(),
        matchedImportHint: ImportedServerHint? = null,
    ) {
        scope.launch {
            addAndLoginServer(
                ServerLoginRequest(
                    serverKind = ServerKind.PLEX,
                    serverUrl = server.preferredUri,
                    username = "Plex",
                    password = token,
                    displayName = server.name,
                    proxyUrl = null,
                ),
                extraEndpointUrls = extraEndpointUrls,
                matchedImportHint = matchedImportHint,
            ).onSuccess { srv ->
                onConnected(srv)
            }.onFailure { err ->
                onError(redactSensitiveText(err.message ?: "连接 Plex 服务器失败"))
            }
        }
    }

    fun stopPollingPlexOAuth() {
        plexPollJob?.cancel()
        plexPollJob = null
    }

    fun switchServer(serverId: String) {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童只读模式下已锁定服务器切换", isError = true)
            return
        }
        if (_uiState.value.activeServer?.id == serverId) {
            closeSheet()
            return
        }
        if (_uiState.value.route is MobileRoute.Player) {
            exitPlayer()
        }
        val gen = serverSwitchGen.incrementAndGet()
        endpointGen.incrementAndGet()
        searchGen.incrementAndGet()
        searchDebounceJob?.cancel()
        serverSwitchJob?.cancel()
        serverSwitchJob = scope.launch {
            runCatchingCancellable {
                repository.switchActiveServer(serverId)
                val servers = repository.listServers()
                val active = servers.firstOrNull { it.id == serverId } ?: servers.firstOrNull()
                active to servers
            }.onSuccess { (active, servers) ->
                if (serverSwitchGen.get() != gen) return@launch
                val caps = active?.let { repository.getBackendCapabilities(it.serverKind) }
                    ?: BackendCapabilities()
                homeGen.incrementAndGet()
                libraryGen.incrementAndGet()
                detailGen.incrementAndGet()
                seasonGen.incrementAndGet()
                searchGen.incrementAndGet()
                personGen.incrementAndGet()
                _uiState.update {
                    it.copy(
                        route = MobileRoute.Tab(MobileTopTab.HOME),
                        backStack = emptyList(),
                        servers = servers,
                        activeServer = active,
                        capabilities = caps,
                        parentLibrariesForKids = emptyList(),
                        parentServerIdForKids = null,
                        meteredPlaybackPauseNotice = false,
                        homeData = null,
                        homeError = null,
                        selectedLibraryId = null,
                        libraryItems = emptyList(),
                        libraryTotalCount = 0,
                        libraryUnplayedOnly = false,
                        libraryFavoritesOnly = false,
                        libraryMinYear = null,
                        libraryMaxYear = null,
                        librarySelectedGenre = null,
                        libraryAvailableGenres = emptyList(),
                        libraryError = null,
                        searchQuery = "",
                        searchLoading = false,
                        searchResults = emptyList(),
                        searchError = null,
                        detail = null,
                        detailSeasons = emptyList(),
                        selectedSeasonId = null,
                        detailEpisodes = emptyList(),
                        personItems = emptyList(),
                        serverEndpoints = emptyList(),
                        routeProbeResults = emptyList(),
                        activeSheet = null,
                    )
                }
                onActiveServerChanged()
                active?.let {
                    loadHome()
                    loadServerEndpoints(it.id)
                    offlineManager.resumeWifiPausedDownloads(
                        activeProfileId = activeIsolationProfileId(),
                        activeServerId = it.id,
                    )
                    showToast("已切换至 ${it.name}")
                }
            }.onFailure { err ->
                if (serverSwitchGen.get() == gen) {
                    showToast(err.message ?: "切换服务器失败", isError = true)
                }
            }
        }
    }

    fun removeServer(serverId: String) {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童只读模式下已锁定服务器修改", isError = true)
            return
        }
        val prevActiveServerId = _uiState.value.activeServer?.id
        val wasActiveServer = prevActiveServerId == serverId
        if (wasActiveServer && _uiState.value.route is MobileRoute.Player) {
            exitPlayer()
        }
        offlineManager.pauseDownloadsForServer(serverId)
        sessionCellularBypassServerIds.remove(serverId)
        if (wasActiveServer) {
            serverSwitchGen.incrementAndGet()
            endpointGen.incrementAndGet()
            searchGen.incrementAndGet()
            searchDebounceJob?.cancel()
            searchDebounceJob = null
        }
        scope.launch {
            runCatchingCancellable {
                repository.removeServer(serverId)
                repository.listServers()
            }.onSuccess { remaining ->
                // Clear Kids Mode read-only borrow binding if the removed personal server was the
                // authorized Kids server so library IDs can NEVER collide with another personal server.
                if (!_uiState.value.kidsModeActive &&
                    prefsStore.settings.value.kidsAuthorizedServerId == serverId
                ) {
                    prefsStore.updateSettings {
                        it.copy(
                            kidsAllowedLibraryIds = emptySet(),
                            kidsAuthorizedServerId = null,
                        )
                    }
                    prefsStore.clearParentLibrariesSnapshot()
                }
                if (prefsStore.getPreKidsPersonalServerId() == serverId) {
                    prefsStore.setPreKidsPersonalServerId(null)
                }
                val nextActive = remaining.firstOrNull { it.isActive } ?: remaining.firstOrNull()
                val activeUnchanged = !wasActiveServer &&
                    remaining.isNotEmpty() &&
                    prevActiveServerId != null &&
                    nextActive?.id == prevActiveServerId
                if (activeUnchanged) {
                    // Deleting an inactive backup server must NEVER wipe the active server's
                    // Detail / Library / Person / Home views (especially on Tablet with persistent rail).
                    _uiState.update { it.copy(servers = remaining) }
                    showToast("已移除服务器")
                    return@onSuccess
                }
                val caps = nextActive?.let { repository.getBackendCapabilities(it.serverKind) }
                    ?: BackendCapabilities()
                homeGen.incrementAndGet()
                libraryGen.incrementAndGet()
                detailGen.incrementAndGet()
                seasonGen.incrementAndGet()
                searchGen.incrementAndGet()
                personGen.incrementAndGet()
                val shouldResetRoute = remaining.isEmpty() || wasActiveServer
                _uiState.update {
                    it.copy(
                        route = if (shouldResetRoute) MobileRoute.Tab(MobileTopTab.HOME) else it.route,
                        backStack = if (shouldResetRoute) emptyList() else it.backStack,
                        servers = remaining,
                        activeServer = nextActive,
                        capabilities = caps,
                        parentLibrariesForKids = emptyList(),
                        parentServerIdForKids = null,
                        homeData = null,
                        selectedLibraryId = null,
                        libraryItems = emptyList(),
                        libraryTotalCount = 0,
                        libraryUnplayedOnly = false,
                        libraryFavoritesOnly = false,
                        libraryMinYear = null,
                        libraryMaxYear = null,
                        librarySelectedGenre = null,
                        libraryAvailableGenres = emptyList(),
                        libraryError = null,
                        searchQuery = "",
                        searchLoading = false,
                        searchResults = emptyList(),
                        searchError = null,
                        detail = null,
                        detailPrimaryEpisodeId = null,
                        detailPrimaryEpisodeSources = emptyList(),
                        detailPrimaryEpisodePreferredSourceId = null,
                        detailSeasons = emptyList(),
                        selectedSeasonId = null,
                        detailEpisodes = emptyList(),
                        personName = "",
                        personLoading = false,
                        personItems = emptyList(),
                        serverEndpoints = emptyList(),
                        routeProbeResults = emptyList(),
                        activeSheet = if (remaining.isEmpty()) MobileSheet.ADD_SERVER else it.activeSheet,
                    )
                }
                onActiveServerChanged()
                if (nextActive != null) {
                    loadHome()
                    loadServerEndpoints(nextActive.id)
                }
                showToast("已移除服务器")
            }.onFailure { err ->
                showToast(err.message ?: "删除服务器失败", isError = true)
            }
        }
    }

    /**
     * Switch between Personal Space and Kids Mode (strict 4-way isolation: library, progress,
     * favorites, and offline cache isolated by active Rust UserProfile id).
     * Atomically resets navigation stack, search query, detail, and season state so zero personal
     * space content can ever leak across profiles.
     */
    fun switchKidsMode(enableKids: Boolean) {
        parentalGateGraceUntilMs = 0L
        if (_uiState.value.route is MobileRoute.Player) {
            exitPlayer()
        }
        val gen = profileGen.incrementAndGet()
        serverSwitchGen.incrementAndGet()
        endpointGen.incrementAndGet()
        searchGen.incrementAndGet()
        searchDebounceJob?.cancel()
        searchDebounceJob = null
        val cachedPersonalLibs = _uiState.value.parentLibrariesForKids.ifEmpty {
            if (!_uiState.value.kidsModeActive) _uiState.value.homeData?.libraries.orEmpty() else emptyList()
        }
        val personalActiveServerBeforeKids = if (enableKids && !_uiState.value.kidsModeActive) {
            _uiState.value.activeServer?.id
        } else {
            null
        }
        scope.launch {
            runCatchingCancellable {
                val all = repository.listProfiles().map(::normalizeDisplayProfile)
                val kidsProfile = all.firstOrNull(::isKidsProfile)
                    ?: repository.createProfile(KIDS_PROFILE_NAME)
                prefsStore.setKidsProfileId(kidsProfile.id)
                val personalProfile = all.firstOrNull { !isKidsProfile(it) } ?: all.first()

                if (enableKids) {
                    repository.exitKidsReadonlyBorrow(kidsProfile.id)
                    val kidsOutcome = profileCoordinator.switchAndLoadProfile(kidsProfile.id)
                    val allowedLibs = prefsStore.settings.value.kidsAllowedLibraryIds
                    val authSrvId = prefsStore.settings.value.kidsAuthorizedServerId
                    if (kidsOutcome.servers.isEmpty() && allowedLibs.isNotEmpty() && !authSrvId.isNullOrBlank()) {
                        // Remember parent's previously active personal server so exiting Kids Mode
                        // restores their exact workspace when multi-server personal profiles exist.
                        if (!personalActiveServerBeforeKids.isNullOrBlank() && personalActiveServerBeforeKids != authSrvId) {
                            prefsStore.setPreKidsPersonalServerId(personalActiveServerBeforeKids)
                        } else {
                            prefsStore.setPreKidsPersonalServerId(null)
                        }
                        // Atomically arm read-only borrow lock, switch to personal profile, and
                        // activate ONLY `authSrvId` inside Rust Core (zero race window, zero self-lock).
                        val borrowedServers = runCatchingCancellable {
                            repository.enterKidsReadonlyBorrow(
                                personalProfileId = personalProfile.id,
                                authorizedServerId = authSrvId,
                                fallbackKidsProfileId = kidsProfile.id,
                            )
                        }.getOrNull()
                        if (borrowedServers != null && borrowedServers.any { it.isActive && it.id == authSrvId }) {
                            val prefs = runCatchingCancellable { repository.getAppPreferences() }
                                .getOrDefault(kidsOutcome.preferences)
                            val outcome = kidsOutcome.copy(
                                activeProfile = personalProfile,
                                servers = borrowedServers,
                                preferences = prefs,
                                requiresServerSetup = borrowedServers.isEmpty(),
                            )
                            Triple(outcome, true, kidsProfile.id)
                        } else {
                            // Authorized personal server was deleted or failed: Rust already rolled back.
                            prefsStore.updateSettings {
                                it.copy(kidsAllowedLibraryIds = emptySet(), kidsAuthorizedServerId = null)
                            }
                            prefsStore.setPreKidsPersonalServerId(null)
                            prefsStore.clearParentLibrariesSnapshot()
                            Triple(kidsOutcome, false, kidsProfile.id)
                        }
                    } else {
                        prefsStore.setPreKidsPersonalServerId(null)
                        Triple(kidsOutcome, false, kidsProfile.id)
                    }
                } else {
                    repository.exitKidsReadonlyBorrow(personalProfile.id)
                    val baseOutcome = profileCoordinator.switchAndLoadProfile(personalProfile.id)
                    val prevPersonalSrvId = prefsStore.getPreKidsPersonalServerId()
                    prefsStore.setPreKidsPersonalServerId(null)
                    val personalOutcome = if (!prevPersonalSrvId.isNullOrBlank() &&
                        baseOutcome.servers.any { it.id == prevPersonalSrvId && !it.isActive }
                    ) {
                        val restoredServers = runCatchingCancellable {
                            repository.switchActiveServer(prevPersonalSrvId)
                            repository.listServers()
                        }.getOrNull()
                        if (!restoredServers.isNullOrEmpty()) {
                            baseOutcome.copy(servers = restoredServers)
                        } else {
                            baseOutcome
                        }
                    } else {
                        baseOutcome
                    }
                    Triple(personalOutcome, false, personalProfile.id)
                }
            }.onSuccess { (outcome, borrowing, displayProfileId) ->
                if (profileGen.get() != gen) return@launch
                prefsStore.updateSettings { it.copy(kidsModeEnabled = enableKids) }
                val activeServer = outcome.servers.firstOrNull { it.isActive } ?: outcome.servers.firstOrNull()
                val caps = activeServer?.let { repository.getBackendCapabilities(it.serverKind) }
                    ?: BackendCapabilities()
                playerEngine.setBufferPreset(outcome.preferences.defaultBufferPreset)
                playerEngine.applySubtitleAppearance(outcome.preferences.subtitleAppearance)
                playerEngine.setAssLibassEnabled(outcome.preferences.enableAssLibass)
                playerEngine.setPreferChineseSubtitle(prefsStore.settings.value.preferChineseSubtitle)

                homeGen.incrementAndGet()
                libraryGen.incrementAndGet()
                detailGen.incrementAndGet()
                seasonGen.incrementAndGet()
                searchGen.incrementAndGet()
                personGen.incrementAndGet()
                val displayProfile = if (borrowing) {
                    UserProfile(id = displayProfileId, name = KIDS_PROFILE_NAME, isActive = true)
                } else {
                    normalizeDisplayProfile(outcome.activeProfile)
                }
                _uiState.update {
                    it.copy(
                        route = MobileRoute.Tab(MobileTopTab.HOME),
                        backStack = emptyList(),
                        parentalGate = null,
                        meteredPlaybackPauseNotice = false,
                        profiles = outcome.profiles.map(::normalizeDisplayProfile),
                        activeProfile = displayProfile,
                        kidsModeActive = enableKids,
                        kidsBorrowingPersonalServer = borrowing,
                        parentLibrariesForKids = cachedPersonalLibs.ifEmpty { it.parentLibrariesForKids },
                        servers = outcome.servers,
                        activeServer = activeServer,
                        capabilities = caps,
                        corePrefs = outcome.preferences,
                        homeData = null,
                        homeLoading = false,
                        homeError = null,
                        selectedLibraryId = null,
                        libraryLoading = false,
                        libraryItems = emptyList(),
                        libraryTotalCount = 0,
                        libraryUnplayedOnly = false,
                        libraryFavoritesOnly = false,
                        libraryMinYear = null,
                        libraryMaxYear = null,
                        librarySelectedGenre = null,
                        libraryAvailableGenres = emptyList(),
                        libraryError = null,
                        searchQuery = "",
                        searchLoading = false,
                        searchResults = emptyList(),
                        searchError = null,
                        recentSearches = prefsStore.getRecentSearches(displayProfile.id),
                        importedPendingServers = prefsStore.getImportedPendingServers(displayProfile.id),
                        detailLoading = false,
                        detail = null,
                        detailError = null,
                        detailSeasons = emptyList(),
                        selectedSeasonId = null,
                        detailEpisodes = emptyList(),
                        detailEpisodesLoading = false,
                        detailEpisodesError = null,
                        personName = "",
                        personLoading = false,
                        personItems = emptyList(),
                        serverEndpoints = emptyList(),
                        routeProbeResults = emptyList(),
                        activeSheet = if (outcome.servers.isEmpty() && !enableKids) MobileSheet.ADD_SERVER else null,
                    )
                }
                onActiveServerChanged()
                if (activeServer != null) {
                    loadHome()
                    loadServerEndpoints(activeServer.id)
                    offlineManager.resumeWifiPausedDownloads(
                        activeProfileId = activeIsolationProfileId(),
                        activeServerId = activeServer.id,
                    )
                }
                showToast(
                    when {
                        enableKids && borrowing -> "已进入儿童空间（仅展示已授权片库，零影响个人记录）"
                        enableKids -> "已进入儿童空间"
                        else -> "已返回个人空间"
                    },
                )
            }.onFailure { err ->
                if (profileGen.get() == gen) {
                    showToast(err.message ?: "切换空间失败", isError = true)
                }
            }
        }
    }

    fun loadServerEndpoints(serverId: String) {
        val gen = endpointGen.incrementAndGet()
        scope.launch {
            runCatchingCancellable { repository.listServerEndpoints(serverId) }.onSuccess { list ->
                if (endpointGen.get() == gen && _uiState.value.activeServer?.id == serverId) {
                    _uiState.update { it.copy(serverEndpoints = list) }
                }
            }
        }
    }

    fun addServerEndpoint(label: String, rawUrl: String) {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童只读模式下已锁定线路管理", isError = true)
            return
        }
        val srvId = _uiState.value.activeServer?.id ?: return
        val gen = endpointGen.incrementAndGet()
        scope.launch {
            runCatchingCancellable { repository.addServerEndpoint(srvId, label, rawUrl) }.onSuccess { list ->
                if (endpointGen.get() == gen && _uiState.value.activeServer?.id == srvId) {
                    _uiState.update { it.copy(serverEndpoints = list) }
                    showToast("已添加备用线路")
                }
            }.onFailure { err ->
                showToast(err.message ?: "添加线路失败", isError = true)
            }
        }
    }

    fun probeActiveServerEndpoints() {
        val srvId = _uiState.value.activeServer?.id ?: return
        val gen = endpointGen.incrementAndGet()
        _uiState.update { it.copy(routeProbing = true) }
        scope.launch {
            runCatchingCancellable { repository.probeServerEndpoints(srvId) }.onSuccess { results ->
                if (endpointGen.get() != gen || _uiState.value.activeServer?.id != srvId) return@launch
                val refreshed = runCatchingCancellable { repository.listServerEndpoints(srvId) }
                    .getOrDefault(_uiState.value.serverEndpoints)
                _uiState.update {
                    it.copy(
                        routeProbing = false,
                        routeProbeResults = results,
                        serverEndpoints = refreshed,
                    )
                }
                showToast("多线路测速完成")
            }.onFailure { err ->
                if (endpointGen.get() == gen) {
                    _uiState.update { it.copy(routeProbing = false) }
                    showToast(err.message ?: "线路测速失败", isError = true)
                }
            }
        }
    }

    fun selectServerEndpoint(rawUrl: String) {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童只读模式下已锁定线路切换", isError = true)
            return
        }
        val srvId = _uiState.value.activeServer?.id ?: return
        val gen = endpointGen.incrementAndGet()
        scope.launch {
            runCatchingCancellable { repository.selectServerEndpoint(srvId, rawUrl) }.onSuccess { updated ->
                if (endpointGen.get() != gen || _uiState.value.activeServer?.id != srvId) return@launch
                val endpoints = runCatchingCancellable { repository.listServerEndpoints(srvId) }.getOrDefault(emptyList())
                val currentRoute = _uiState.value.route
                val currentDetailId = (currentRoute as? MobileRoute.Detail)?.itemId
                val currentSearchQuery = _uiState.value.searchQuery
                homeGen.incrementAndGet()
                libraryGen.incrementAndGet()
                detailGen.incrementAndGet()
                searchGen.incrementAndGet()
                homeNeedsSilentRefresh = false
                _uiState.update {
                    it.copy(
                        activeServer = updated,
                        serverEndpoints = endpoints,
                        servers = it.servers.map { s -> if (s.id == updated.id) updated else s },
                        // Purge stale posters & URLs bound to the old LAN/WAN endpoint immediately
                        homeData = null,
                        homeError = null,
                        libraryItems = emptyList(),
                        libraryTotalCount = 0,
                        libraryError = null,
                        searchResults = emptyList(),
                        detail = if (currentDetailId != null) null else it.detail,
                    )
                }
                onActiveServerChanged()
                loadHome()
                if (_uiState.value.selectedLibraryId != null) {
                    loadLibraryItems(reset = true)
                }
                if (currentDetailId != null) {
                    loadDetail(currentDetailId)
                }
                if (currentRoute == MobileRoute.Tab(MobileTopTab.SEARCH) && currentSearchQuery.isNotBlank()) {
                    updateSearchQuery(currentSearchQuery, immediate = true)
                }
                showToast("已切换至选定线路并刷新片库")
            }.onFailure { err ->
                if (endpointGen.get() == gen) {
                    showToast(err.message ?: "切换线路失败", isError = true)
                }
            }
        }
    }

    fun removeServerEndpoint(endpointId: Long, rawUrl: String) {
        if (_uiState.value.kidsBorrowingPersonalServer) {
            showToast("儿童只读模式下已锁定线路修改", isError = true)
            return
        }
        val srvId = _uiState.value.activeServer?.id ?: return
        val gen = endpointGen.incrementAndGet()
        scope.launch {
            runCatchingCancellable { repository.removeServerEndpoint(srvId, endpointId) }.onSuccess { endpoints ->
                if (endpointGen.get() != gen || _uiState.value.activeServer?.id != srvId) return@launch
                _uiState.update {
                    it.copy(
                        serverEndpoints = endpoints,
                        routeProbeResults = it.routeProbeResults.filterNot { r -> r.baseUrl == rawUrl },
                    )
                }
                showToast("已删除备用线路")
            }.onFailure { err ->
                if (endpointGen.get() == gen) {
                    showToast(err.message ?: "删除线路失败", isError = true)
                }
            }
        }
    }

    suspend fun pushServerToTv(
        pairUrl: String,
        serverKind: ServerKind,
        serverUrl: String,
        username: String,
        password: String,
        displayName: String?,
        optionalTvProxy: String?,
    ): Result<Unit> = runCatchingCancellable {
        val cleanProxy = optionalTvProxy?.trim()?.takeIf { it.isNotEmpty() }?.let {
            repository.validateTvProxyUrl(it)
        }
        repository.pushServerToLanTv(
            pairUrl = pairUrl.trim(),
            request = ServerLoginRequest(
                serverKind = serverKind,
                serverUrl = serverUrl.trim(),
                username = username.trim(),
                password = password,
                displayName = displayName?.trim()?.takeIf { it.isNotEmpty() },
                proxyUrl = cleanProxy,
            ),
        )
    }

    suspend fun exportEncryptedConfig(passphrase: String): Result<String> = runCatchingCancellable {
        profileCoordinator.exportEncryptedBundle(passphrase)
    }

    suspend fun importEncryptedConfigStripTvProxies(
        payload: String,
        passphrase: String,
    ): Result<MobileConfigImportReport> = runCatchingCancellable {
        val report = repository.importEncryptedConfigStripProxies(payload.trim(), passphrase.trim())
        val updatedPrefs = runCatchingCancellable { repository.getAppPreferences() }.getOrDefault(_uiState.value.corePrefs)
        _uiState.update { it.copy(corePrefs = updatedPrefs) }
        playerEngine.setBufferPreset(updatedPrefs.defaultBufferPreset)
        playerEngine.applySubtitleAppearance(updatedPrefs.subtitleAppearance)
        playerEngine.setAssLibassEnabled(updatedPrefs.enableAssLibass)
        _uiState.value.activeServer?.id?.let(::loadServerEndpoints)
        report
    }

    fun updateCorePreferences(
        allowSessionOnlyInKidsBorrow: Boolean = false,
        transform: (AppPreferences) -> AppPreferences,
    ) {
        val st = _uiState.value
        val next = transform(st.corePrefs)
        if (st.kidsBorrowingPersonalServer) {
            if (!allowSessionOnlyInKidsBorrow) {
                showToast("儿童只读模式下已锁定主空间默认偏好设置", isError = true)
                return
            }
            // In-player subtitle style / libass / buffer overrides apply ONLY to the current
            // playback session without writing to Rust SQLite or polluting Personal Space defaults.
            if (savedPersonalCorePrefsBeforeKidsSession == null) {
                savedPersonalCorePrefsBeforeKidsSession = st.corePrefs
            }
            _uiState.update { it.copy(corePrefs = next) }
            playerEngine.setBufferPreset(next.defaultBufferPreset)
            playerEngine.applySubtitleAppearance(next.subtitleAppearance)
            playerEngine.setAssLibassEnabled(next.enableAssLibass)
            return
        }
        _uiState.update { it.copy(corePrefs = next) }
        playerEngine.setBufferPreset(next.defaultBufferPreset)
        playerEngine.applySubtitleAppearance(next.subtitleAppearance)
        playerEngine.setAssLibassEnabled(next.enableAssLibass)
        scope.launch {
            runCatchingCancellable { repository.saveAppPreferences(next) }.onSuccess { saved ->
                _uiState.update { it.copy(corePrefs = saved) }
            }.onFailure { err ->
                showToast(err.message ?: "保存偏好失败", isError = true)
            }
        }
    }

    fun updateCellularQuality(tier: CellularQualityTier) {
        sessionCellularBypassServerIds.clear()
        prefsStore.updateSettings { it.copy(cellularQuality = tier) }
        showToast("5G 蜂窝画质已设为：${tier.label}")
    }

    fun updateWifiOnlyDownload(enabled: Boolean) {
        prefsStore.updateSettings { it.copy(wifiOnlyDownload = enabled) }
        if (!enabled) {
            val resumed = offlineManager.resumeWifiPausedDownloads(
                activeProfileId = activeIsolationProfileId(),
                activeServerId = _uiState.value.activeServer?.id,
            )
            if (resumed > 0) {
                showToast("已关闭仅 Wi-Fi 限制，自动续传 $resumed 项离线缓存")
            }
        }
    }

    fun updateAutoPip(enabled: Boolean) {
        prefsStore.updateSettings { it.copy(autoPipOnBackground = enabled) }
    }

    fun updatePreferChineseSub(enabled: Boolean) {
        prefsStore.updateSettings { it.copy(preferChineseSubtitle = enabled) }
        playerEngine.setPreferChineseSubtitle(enabled)
    }

    fun updateOtaChannel(channel: String) {
        val phase = appUpdater.state.value.phase
        if (phase == io.github.luissuarez.frama.platform.UpdateInstallPhase.DOWNLOADING ||
            phase == io.github.luissuarez.frama.platform.UpdateInstallPhase.VERIFYING
        ) {
            return
        }
        val normalized = if (channel == "github") "github" else "oci"
        prefsStore.updateSettings { it.copy(updateChannel = normalized) }
        appUpdater.reset()
        _uiState.update { it.copy(updateInfo = null, updateError = null) }
        checkForUpdates(manual = false)
    }

    fun checkForUpdates(manual: Boolean = true) {
        val channel = _uiState.value.mobileSettings.updateChannel
        val customSource = if (channel == "github") GITHUB_DIRECT_RELEASE_URL else null
        _uiState.update { it.copy(updateChecking = true, updateError = null) }
        scope.launch {
            runCatchingCancellable {
                repository.checkAppUpdate(
                    currentVersion = appVersion,
                    preferredAbi = appUpdater.preferredAbi,
                    customSourceUrl = customSource,
                )
            }.onSuccess { info ->
                _uiState.update { it.copy(updateChecking = false, updateInfo = info, updateError = null) }
                if (manual && !info.hasUpdate) {
                    showToast("当前已是最新版本 ($appVersion)")
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        updateChecking = false,
                        updateError = redactSensitiveText(err.message ?: "检查更新失败"),
                    )
                }
            }
        }
    }

    fun startOtaDownload() {
        val info = _uiState.value.updateInfo ?: return
        scope.launch {
            appUpdater.downloadAndInstall(info)
        }
    }

    private suspend fun refreshServersAndReload(active: ServerProfile) {
        val servers = repository.listServers()
        val caps = repository.getBackendCapabilities(active.serverKind)
        val serverChanged = _uiState.value.activeServer?.id != active.id
        homeGen.incrementAndGet()
        libraryGen.incrementAndGet()
        detailGen.incrementAndGet()
        seasonGen.incrementAndGet()
        searchGen.incrementAndGet()
        personGen.incrementAndGet()
        searchDebounceJob?.cancel()
        searchDebounceJob = null
        _uiState.update { cur ->
            val shouldResetRoute = serverChanged &&
                (cur.route is MobileRoute.Detail || cur.route is MobileRoute.Person)
            cur.copy(
                route = if (shouldResetRoute) MobileRoute.Tab(MobileTopTab.HOME) else cur.route,
                backStack = if (shouldResetRoute) emptyList() else cur.backStack,
                servers = servers,
                activeServer = active,
                capabilities = caps,
                homeData = null,
                homeError = null,
                selectedLibraryId = null,
                libraryItems = emptyList(),
                libraryTotalCount = 0,
                libraryUnplayedOnly = false,
                libraryFavoritesOnly = false,
                libraryMinYear = null,
                libraryMaxYear = null,
                librarySelectedGenre = null,
                libraryAvailableGenres = emptyList(),
                libraryError = null,
                searchQuery = if (serverChanged) "" else cur.searchQuery,
                searchLoading = false,
                searchResults = if (serverChanged) emptyList() else cur.searchResults,
                searchError = if (serverChanged) null else cur.searchError,
                detail = if (serverChanged) null else cur.detail,
                detailError = if (serverChanged) null else cur.detailError,
                detailSeasons = if (serverChanged) emptyList() else cur.detailSeasons,
                selectedSeasonId = if (serverChanged) null else cur.selectedSeasonId,
                detailEpisodes = if (serverChanged) emptyList() else cur.detailEpisodes,
                personItems = if (serverChanged) emptyList() else cur.personItems,
                serverEndpoints = emptyList(),
                routeProbeResults = emptyList(),
                activeSheet = null,
            )
        }
        onActiveServerChanged()
        loadHome()
        loadServerEndpoints(active.id)
    }

    private fun attachIsolatedLocalSubtitles(plan: PlaybackPlan): PlaybackPlan {
        val localAttachments = queryLocalSubtitlesForPlan(plan)
        if (localAttachments.isEmpty()) return plan
        val localExt = localSubtitleStore.toExternalSubtitles(localAttachments)
        val merged = (plan.externalSubtitles + localExt).distinctBy { it.id }
        return plan.copy(externalSubtitles = merged)
    }

    private fun queryLocalSubtitlesForPlan(plan: PlaybackPlan): List<LocalSubtitleAttachment> {
        val profileId = activeIsolationProfileId()
        val serverId = plan.serverId ?: _uiState.value.activeServer?.id ?: "offline"
        val itemScope = plan.seriesId ?: plan.itemId
        val episodeScope = if (!plan.seriesId.isNullOrBlank()) plan.itemId else null
        return localSubtitleStore.listForScope(
            profileId = profileId,
            serverId = serverId,
            itemId = itemScope,
            episodeId = episodeScope,
            sourceId = plan.mediaSourceId,
        )
    }

    private fun startPeriodicProgressReporter() {
        progressReportJob?.cancel()
        progressReportJob = scope.launch {
            while (true) {
                delay(12_000L)
                val st = _uiState.value
                if (st.route !is MobileRoute.Player) break
                val transport = playerEngine.state.value.transport
                if (transport == TransportState.PLAYING || transport == TransportState.PAUSED) {
                    val offlineRec = st.playingOfflineRecord
                    if (offlineRec != null) {
                        val posMs = playerEngine.currentPositionMs().coerceAtLeast(0L)
                        offlineManager.updatePlaybackProgress(offlineRec.key, posMs)
                        runCatchingCancellable {
                            repository.recordOfflineCachedPlaybackProgress(
                                serverId = offlineRec.serverId,
                                itemId = offlineRec.episodeId ?: offlineRec.itemId,
                                mediaSourceId = offlineRec.mediaSourceId.ifEmpty { "offline-local" },
                                positionMs = posMs,
                                durationMs = offlineRec.durationMs,
                                isStopped = false,
                                clientSeq = repository.allocateClientPlaybackSeq(),
                            )
                        }
                    } else {
                        sessionController.reportPeriodicProgress(isPaused = transport == TransportState.PAUSED)
                    }
                }
            }
        }
    }

    private fun sanitizeCardForKidsBorrow(card: MediaCard): MediaCard = card.copy(
        resumePositionMs = 0L,
        playedPercentage = null,
    )

    private fun sanitizeDetailForKidsBorrow(detail: ItemDetail): ItemDetail = detail.copy(
        resumePositionMs = 0L,
        isPlayed = false,
        isFavorite = false,
    )

    private fun sanitizeEpisodeForKidsBorrow(ep: EpisodeItem): EpisodeItem = ep.copy(
        resumePositionMs = 0L,
        playedPercentage = null,
    )

    private fun isKidsProfile(profile: UserProfile): Boolean {
        val savedId = prefsStore.getKidsProfileId()
        if (savedId != null) return profile.id == savedId
        val normalized = profile.name.trim().lowercase()
        return normalized == "儿童模式" || normalized == "儿童空间" || normalized == "kids" || normalized == "kids mode"
    }

    private fun persistSubtitleSelectionMemory(
        plan: PlaybackPlan,
        externalId: String?,
        label: String?,
        language: String?,
    ) {
        if (_uiState.value.kidsBorrowingPersonalServer || _uiState.value.activeServer == null) return
        scope.launch {
            runCatchingCancellable {
                repository.savePlaybackSelection(
                    PlaybackSelectionMemoryInput(
                        itemId = plan.itemId,
                        seriesId = plan.seriesId,
                        updateSubtitle = true,
                        subtitleMode = "track",
                        subtitleLanguage = language,
                        subtitleLabel = label,
                        subtitleExternalId = externalId,
                    ),
                )
            }
        }
    }

    private fun buildRememberedSelectionPreservingAudio(
        plan: PlaybackPlan,
        subtitleExternalId: String,
        subtitleLabel: String,
        subtitleLanguage: String?,
    ): RememberedTrackSelection {
        val selectedAudio = playerEngine.tracks.value.audioTracks.firstOrNull { it.isSelected }
        val prev = plan.rememberedSelection
        return RememberedTrackSelection(
            exactSourceMatch = true,
            audioLanguage = selectedAudio?.language ?: prev?.audioLanguage,
            audioLabel = selectedAudio?.label ?: prev?.audioLabel,
            audioCodec = selectedAudio?.codec ?: prev?.audioCodec,
            audioTrackIndex = selectedAudio?.streamIndex ?: prev?.audioTrackIndex,
            subtitleMode = "track",
            subtitleLanguage = subtitleLanguage,
            subtitleLabel = subtitleLabel,
            subtitleExternalId = subtitleExternalId,
        )
    }

    private fun encodeEpisodeSnapshots(snaps: List<EpisodePlayedSnapshot>): String {
        val arr = JSONArray()
        snaps.forEach { s ->
            val obj = JSONObject().apply {
                put("id", s.episodeId)
                put("played", s.played)
                put("resumeMs", s.resumePositionMs)
                if (s.playedPercentage != null) put("pct", s.playedPercentage)
                if (s.durationMs != null) put("durMs", s.durationMs)
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun decodeEpisodeSnapshots(raw: String): List<EpisodePlayedSnapshot>? = runCatching {
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                add(
                    EpisodePlayedSnapshot(
                        episodeId = obj.getString("id"),
                        played = obj.optBoolean("played", false),
                        resumePositionMs = obj.optLong("resumeMs", 0L).coerceAtLeast(0L),
                        playedPercentage = if (obj.has("pct")) obj.optDouble("pct") else null,
                        durationMs = if (obj.has("durMs")) obj.optLong("durMs") else null,
                    ),
                )
            }
        }
    }.getOrNull()

    fun switchOfflineToOnlinePlayback(bypassCellularCap: Boolean = false) {
        val st = _uiState.value
        val route = st.route as? MobileRoute.Player ?: return
        val offlineRec = st.playingOfflineRecord
        if (offlineRec != null && st.activeServer?.id != offlineRec.serverId) {
            showToast("该离线影片属于其他服务器，请先切回原服务器后再在线播放", isError = true)
            return
        }
        if (bypassCellularCap) {
            st.activeServer?.id?.let { sessionCellularBypassServerIds += it }
        }
        val resumeMs = playerEngine.currentPositionMs().coerceAtLeast(0L)
        if (!MobileNetworkHelper.isNetworkConnected(appContext)) {
            showToast("当前无网络连接，暂无法切换在线播放", isError = true)
            return
        }
        // Keep the active local offline session intact while resolving online PlaybackPlan so a
        // weak-network/captive-portal failure NEVER kills offline playback or strands the user.
        val targetItemId = st.activePlan?.itemId?.takeIf { it.isNotBlank() } ?: route.itemId
        val gen = playbackGen.incrementAndGet()
        lastHandledEndedSessionId = null
        subtitleOpJob?.cancel()
        subtitleOpJob = null
        _uiState.update { it.copy(playerLoading = true, activeSheet = null) }
        showToast("正在切换在线版本，保持当前进度续播…")
        scope.launch {
            runCatchingCancellable {
                val maxBitrate = resolveCellularMaxBitrateBps(bypassCellularCap)
                val next = sessionController.resolvePlaybackManaged(
                    itemId = targetItemId,
                    mediaSourceId = null,
                    maxBitrateBps = maxBitrate,
                )
                val poster = next.posterUrl ?: st.activePlan?.posterUrl ?: lookupPosterUrlForItem(next.itemId, next.seriesId)
                val enriched = attachIsolatedLocalSubtitles(next).let { p ->
                    if (poster != null && p.posterUrl == null) p.copy(posterUrl = poster) else p
                }
                val epCtx = runCatchingCancellable { repository.getEpisodePlaybackContext(targetItemId) }
                    .getOrDefault(st.episodeContext)
                enriched to epCtx
            }.onSuccess { (nextPlan, epCtx) ->
                if (playbackGen.get() != gen || _uiState.value.route !is MobileRoute.Player) {
                    sessionController.revokeDiscardedPlan(nextPlan)
                    return@launch
                }
                if (_uiState.value.playingOfflineRecord != null) {
                    checkpointActiveOfflineProgress(markStopped = true, flushIfOnline = true)
                }
                val localSubs = queryLocalSubtitlesForPlan(nextPlan)
                val safeEpCtx = if (_uiState.value.kidsBorrowingPersonalServer) {
                    epCtx.copy(seasonEpisodes = epCtx.seasonEpisodes.map(::sanitizeEpisodeForKidsBorrow))
                } else {
                    epCtx
                }
                _uiState.update {
                    it.copy(
                        route = MobileRoute.Player(
                            itemId = nextPlan.itemId,
                            mediaSourceId = nextPlan.mediaSourceId,
                            offlineRecordKey = null,
                        ),
                        playerLoading = false,
                        playerError = null,
                        playerErrorCanBypassCellularCap = false,
                        activePlan = nextPlan,
                        episodeContext = safeEpCtx,
                        playingOfflineRecord = null,
                        playerLocalSubtitles = localSubs,
                        playerSeasons = emptyList(),
                        playerSelectedSeasonId = safeEpCtx.seasonId ?: it.playerSelectedSeasonId,
                        playerSeasonEpisodes = safeEpCtx.seasonEpisodes.ifEmpty { it.playerSeasonEpisodes },
                        playerSeasonEpisodesLoading = false,
                        playerSeasonEpisodesError = null,
                    )
                }
                sessionController.startSession(nextPlan, resumeMs, autoPlay = true)
                showToast("已切换至在线版本播放")
            }.onFailure { err ->
                if (playbackGen.get() == gen) {
                    _uiState.update { it.copy(playerLoading = false) }
                    val canBypass = !bypassCellularCap &&
                        resolveCellularMaxBitrateBps(false) != null &&
                        isCellularBitrateCapError(
                            err = err,
                            isOnline = MobileNetworkHelper.isNetworkConnected(appContext),
                        )
                    if (canBypass) {
                        showToast(
                            err.message ?: "5G 限码下无法切入在线播放",
                            isError = true,
                            actionLabel = "原画直出",
                            onAction = { switchOfflineToOnlinePlayback(bypassCellularCap = true) },
                        )
                    } else {
                        showToast(err.message ?: "切换在线失败，已保留本地离线播放", isError = true)
                    }
                }
            }
        }
    }

    internal sealed interface CloudResumeState {
        data object Unknown : CloudResumeState
        data object Completed : CloudResumeState
        data class InProgress(val positionMs: Long) : CloudResumeState
    }

    companion object {
        internal fun resolveOfflinePlaybackStartPositionMs(
            startFromBeginning: Boolean,
            localResumeMs: Long,
            cloudState: CloudResumeState,
            cloudCompletedBaseline: Boolean = false,
        ): Long {
            if (startFromBeginning) return 0L
            val safeLocal = localResumeMs.coerceAtLeast(0L)
            return when (cloudState) {
                CloudResumeState.Completed -> {
                    // Only reset a stale local bookmark to 0 when the cloud item TRANSITIONED to
                    // Completed after the local file was cached (e.g. finished on living-room TV).
                    // If the title was ALREADY marked watched (`cloudCompletedBaseline == true`),
                    // preserve the user's offline rewatch bookmark instead of wiping it on reconnect!
                    if (cloudCompletedBaseline) safeLocal else 0L
                }
                is CloudResumeState.InProgress -> maxOf(safeLocal, cloudState.positionMs.coerceAtLeast(0L))
                CloudResumeState.Unknown -> safeLocal
            }
        }

        /**
         * Returns true ONLY when the active stream's known bitrate is strictly within [cellularCapBps].
         * Interleaved MKV/MP4 progressive streams with unknown or above-cap bitrates MUST pause and
         * gate when entering metered cellular — even in Audio-Only mode — because disabling video
         * decoding locally does NOT stop the network stack from downloading the full 4K video bytes.
         */
        internal fun isActivePlanWithinCellularCap(
            plan: PlaybackPlan?,
            cellularCapBps: Long,
        ): Boolean {
            if (plan == null || cellularCapBps <= 0L) return false
            val activeSource = plan.mediaSources.firstOrNull { it.id == plan.mediaSourceId }
                ?: plan.mediaSources.singleOrNull()
            val bitrate = activeSource?.bitrate?.takeIf { it > 0L } ?: return false
            return bitrate <= cellularCapBps
        }

        internal fun resolveCellularResumeMediaSourceId(
            plan: PlaybackPlan?,
            fallbackSourceId: String?,
            cellularCapBps: Long?,
        ): String? {
            val currentId = plan?.mediaSourceId?.takeIf { it.isNotBlank() } ?: fallbackSourceId?.takeIf { it.isNotBlank() }
            if (cellularCapBps == null || plan == null || plan.mediaSources.size <= 1) {
                return currentId
            }
            val currentSource = plan.mediaSources.firstOrNull { it.id == currentId }
            val currentBitrate = currentSource?.bitrate
            val hasAlternativeWithinCap = plan.mediaSources.any { src ->
                src.id != currentId && (
                    (src.bitrate != null && src.bitrate!! <= cellularCapBps) ||
                        (currentBitrate != null && src.bitrate != null && src.bitrate!! < currentBitrate)
                    )
            }
            // When the user has a lighter alternative version alongside a high-bitrate source,
            // let Rust Core's bitrate-cap selector pick the matching lightweight source automatically
            // instead of pinning the 4K source and forcing an unsupported transcode error.
            return if (hasAlternativeWithinCap && (currentBitrate == null || currentBitrate > cellularCapBps)) {
                null
            } else {
                currentId
            }
        }
        const val ALL_LIBRARIES_SENTINEL = "__all_libraries__"
        private const val KIDS_PROFILE_NAME = "儿童模式"
        internal const val PARENTAL_LOCKOUT_MS = 30_000L
        private const val GITHUB_DIRECT_RELEASE_URL =
            "https://api.github.com/repos/Luis-suarez/frama/releases/latest"

        /**
         * Bound wall-clock lockout remainder into `[0, 30_000ms]` so NTP jumps or manual device clock
         * edits can never lock parents out for hours or prematurely bypass the cooldown.
         */
        internal fun clampParentalLockoutRemainingMs(
            lockoutUntilWallMs: Long,
            nowWallMs: Long,
        ): Long = (lockoutUntilWallMs - nowWallMs).coerceIn(0L, PARENTAL_LOCKOUT_MS)

        internal fun extractSecondaryImportEndpointUrls(
            primaryUrl: String,
            candidateUrls: List<String>,
        ): List<String> {
            val normalizedPrimary = primaryUrl.trim().trimEnd('/').lowercase()
            val seen = linkedSetOf(normalizedPrimary)
            val result = mutableListOf<String>()
            candidateUrls.forEach { raw ->
                val clean = raw.trim().trimEnd('/')
                val lower = clean.lowercase()
                if ((lower.startsWith("http://") || lower.startsWith("https://")) && seen.add(lower)) {
                    result += clean
                }
            }
            return result
        }

        internal fun removeLoggedInImportHint(
            pending: List<ImportedServerHint>,
            loggedInRequest: ServerLoginRequest,
            matchedHint: ImportedServerHint?,
        ): List<ImportedServerHint> {
            if (pending.isEmpty()) return pending
            val reqUrl = loggedInRequest.serverUrl.trim().trimEnd('/').lowercase()
            val reqUser = loggedInRequest.username.trim().lowercase()
            return pending.filterNot { hint ->
                if (matchedHint != null && hint == matchedHint) {
                    true
                } else {
                    hint.serverKind == loggedInRequest.serverKind &&
                        hint.baseUrl.trim().trimEnd('/').lowercase() == reqUrl &&
                        hint.username.trim().lowercase() == reqUser
                }
            }
        }

        /**
         * Strictly sanitize Kids library authorization IDs against the target server's live
         * library set — clears stale bindings when switching to a different server or when
         * server-side libraries were deleted.
         */
        internal fun sanitizeKidsAuthorizedLibraryIds(
            candidateIds: Set<String>,
            availableLibraryIds: Set<String>,
            authorizedServerId: String?,
            targetServerId: String?,
        ): Set<String> {
            if (availableLibraryIds.isEmpty()) return emptySet()
            if (!authorizedServerId.isNullOrBlank() &&
                !targetServerId.isNullOrBlank() &&
                authorizedServerId != targetServerId
            ) {
                return emptySet()
            }
            return candidateIds intersect availableLibraryIds
        }

        /**
         * Merge cloud resume position with local offline bookmark so Episode rows, Player episode
         * picker, and primary resume target stay 100% consistent offline and in Kids Readonly mode.
         */
        internal fun resolveEffectiveEpisodeResumeMs(
            cloudResumeMs: Long,
            offlineRecord: OfflineDownloadRecord?,
        ): Long {
            val offlineResumeMs = offlineRecord
                ?.takeIf { it.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED }
                ?.lastPositionMs
                ?.coerceAtLeast(0L)
                ?: 0L
            return maxOf(cloudResumeMs.coerceAtLeast(0L), offlineResumeMs)
        }

        internal fun formatSeasonEpisodeCode(seasonNumber: Int?, episodeNumber: Int?): String {
            val s = (seasonNumber ?: 1).coerceAtLeast(0)
            val e = (episodeNumber ?: 1).coerceAtLeast(0)
            return "S${s.toString().padStart(2, '0')}E${e.toString().padStart(2, '0')}"
        }

        /**
         * Round-robin interleave per-library batches for `ALL_LIBRARIES_SENTINEL` so newest Series,
         * Anime, and Documentaries surface right alongside newest Movies instead of concatenating
         * entire per-library buckets verbatim.
         */
        internal fun interleaveLibraryBatches(batches: List<List<MediaCard>>): List<MediaCard> {
            if (batches.size <= 1) return batches.firstOrNull().orEmpty()
            val maxSize = batches.maxOfOrNull { it.size } ?: 0
            val out = ArrayList<MediaCard>(batches.sumOf { it.size })
            for (idx in 0 until maxSize) {
                for (batch in batches) {
                    if (idx < batch.size) {
                        out.add(batch[idx])
                    }
                }
            }
            return out
        }

        /**
         * Global merge-sort for cross-library (`ALL_LIBRARIES_SENTINEL`) views so ratings, years,
         * and titles sort accurately across Movies + Series + Anime + Documentaries rather than
         * concatenating per-library buckets verbatim.
         */
        internal fun sortMergedLibraryItems(
            items: List<MediaCard>,
            sort: LibrarySortOption,
            ascending: Boolean,
        ): List<MediaCard> {
            val sorted = when (sort) {
                LibrarySortOption.RATING -> items.sortedWith(
                    compareBy<MediaCard> { it.rating == null }
                        .thenBy { if (ascending) (it.rating ?: Float.MAX_VALUE) else -(it.rating ?: -1f) }
                        .thenBy { it.title.lowercase() },
                )
                LibrarySortOption.YEAR -> items.sortedWith(
                    compareBy<MediaCard> { it.year == null }
                        .thenBy { if (ascending) (it.year ?: Int.MAX_VALUE) else -(it.year ?: Int.MIN_VALUE) }
                        .thenBy { it.title.lowercase() },
                )
                LibrarySortOption.TITLE -> if (ascending) {
                    items.sortedBy { it.title.lowercase() }
                } else {
                    items.sortedByDescending { it.title.lowercase() }
                }
                LibrarySortOption.DATE_ADDED -> items
            }
            return sorted
        }

        internal fun extractAvailableGenres(
            items: List<MediaCard>,
            fallback: List<String> = emptyList(),
        ): List<String> {
            val counts = LinkedHashMap<String, Int>()
            items.forEach { card ->
                card.genres.forEach { raw ->
                    val g = raw.trim()
                    if (g.isNotEmpty()) {
                        counts[g] = (counts[g] ?: 0) + 1
                    }
                }
            }
            if (counts.isEmpty()) return fallback
            return counts.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .map { it.key }
                .take(12)
        }

        /**
         * Sort seasons so regular numbered seasons (`seasonNumber > 0`, non-Specials) come first
         * in ascending order while Season 0 / Specials trail at the end, ensuring multi-season
         * resume never accidentally starts on Season 0 Specials.
         */
        internal fun orderSeasonsForResume(seasons: List<SeasonInfo>): List<SeasonInfo> {
            fun isSpecial(s: SeasonInfo): Boolean {
                val n = s.seasonNumber
                if (n != null && n <= 0) return true
                val t = s.title.trim().lowercase()
                return t == "specials" || t.contains("特别篇") || t.contains("特典") || t == "season 0"
            }
            return seasons.sortedWith(
                compareBy<SeasonInfo> { isSpecial(it) }
                    .thenBy { it.seasonNumber ?: Int.MAX_VALUE },
            )
        }

        internal fun pickBestEpisodeFromList(
            episodes: List<EpisodeItem>,
            offlineResumeByEpisodeId: Map<String, Long> = emptyMap(),
        ): EpisodeItem? {
            fun effectiveResumeMs(ep: EpisodeItem): Long =
                maxOf(ep.resumePositionMs.coerceAtLeast(0L), (offlineResumeByEpisodeId[ep.id] ?: 0L).coerceAtLeast(0L))

            fun effectivePlayedPct(ep: EpisodeItem): Double {
                val cloudPct = ep.playedPercentage?.coerceIn(0.0, 100.0)
                val dur = ep.durationMs
                val effResume = effectiveResumeMs(ep)
                val resumePct = if (dur != null && dur > 0L && effResume > 0L) {
                    (effResume.toDouble() / dur.toDouble() * 100.0).coerceIn(0.0, 100.0)
                } else {
                    null
                }
                return maxOf(cloudPct ?: 0.0, resumePct ?: 0.0)
            }

            return episodes.firstOrNull { ep ->
                effectiveResumeMs(ep) > 5_000L && effectivePlayedPct(ep) < 95.0
            } ?: episodes.firstOrNull { ep ->
                effectivePlayedPct(ep) < 95.0
            } ?: episodes.firstOrNull()
        }

        /**
         * Strictly distinguish true 5G cellular bitrate/transcode caps from connectivity loss
         * (tunnels, timeouts, DNS/5xx errors) so network outages keep automatic recovery active
         * and never mislead the user with an "Original Quality" bypass button.
         */
        internal fun matchesImportedServerHint(
            hint: ImportedServerHint,
            request: ServerLoginRequest,
            connectedServer: ServerProfile? = null,
        ): Boolean {
            if (hint.serverKind != request.serverKind) return false
            val hintUrls = (listOf(hint.baseUrl) + hint.endpointUrls)
                .map { it.trim().trimEnd('/').lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()
            val reqUrl = request.serverUrl.trim().trimEnd('/').lowercase()
            val connUrl = connectedServer?.baseUrl?.trim()?.trimEnd('/')?.lowercase().orEmpty()
            if (reqUrl in hintUrls || (connUrl.isNotEmpty() && connUrl in hintUrls)) {
                return true
            }
            if (hint.serverKind == ServerKind.PLEX) {
                val hintName = hint.name.trim()
                val reqName = request.displayName?.trim().orEmpty()
                val connName = connectedServer?.name?.trim().orEmpty()
                if (hintName.isNotEmpty() &&
                    (hintName.equals(reqName, ignoreCase = true) || hintName.equals(connName, ignoreCase = true))
                ) {
                    return true
                }
            }
            return false
        }

        internal fun shouldRebuildOnlineSessionOnSeekOrResume(
            isOffline: Boolean,
            isSessionTerminated: Boolean,
            transport: TransportState,
        ): Boolean = !isOffline && (isSessionTerminated || transport == TransportState.ENDED)

        internal fun isCellularBitrateCapError(err: Throwable, isOnline: Boolean): Boolean {
            if (!isOnline) return false
            if (err is FramaError.UnsupportedMedia) return true
            if (err is FramaError.Network || err is FramaError.AuthFailed || err is FramaError.NoActiveServer) {
                return false
            }
            val msg = err.message.orEmpty().lowercase()
            if (msg.contains("timeout") ||
                msg.contains("timed out") ||
                msg.contains("超时") ||
                msg.contains("connect") ||
                msg.contains("连接失败") ||
                msg.contains("无法连接") ||
                msg.contains("dns") ||
                msg.contains("network") ||
                msg.contains("离线") ||
                msg.contains("unreachable") ||
                msg.contains("refused") ||
                msg.contains("502") ||
                msg.contains("503") ||
                msg.contains("504") ||
                msg.contains("404") ||
                msg.contains("401") ||
                msg.contains("403")
            ) {
                return false
            }
            return msg.contains("码率") ||
                msg.contains("转码") ||
                msg.contains("bitrate") ||
                msg.contains("transcode") ||
                msg.contains("unsupported") ||
                msg.contains("不支持") ||
                msg.contains("直出")
        }
    }
}
