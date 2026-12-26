package io.github.luissuarez.frama.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.luissuarez.frama.domain.AppPreferences
import io.github.luissuarez.frama.domain.AppUpdateInfo
import io.github.luissuarez.frama.domain.BackendCapabilities
import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.domain.HomeData
import io.github.luissuarez.frama.domain.ItemDetail
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.MediaLibraryView
import io.github.luissuarez.frama.domain.PersonCredit
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.UserProfile
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.platform.AppUpdater
import io.github.luissuarez.frama.platform.NoOpAppUpdater
import io.github.luissuarez.frama.player.PlaybackSessionController
import io.github.luissuarez.frama.player.PlayerEngine
import io.github.luissuarez.frama.player.VideoViewportSlot
import io.github.luissuarez.frama.state.ProfileSessionCoordinator
import io.github.luissuarez.frama.ui.theme.FramaTheme
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val COMPLETED_THRESHOLD_PERCENT = 95.0
private const val RECENT_FAVORITE_OVERRIDE_WINDOW_MS = 20_000L
private const val AUTO_UPDATE_STARTUP_DELAY_MS = 4_000L

internal fun shouldShowAutoUpdatePrompt(
    info: AppUpdateInfo?,
    isMainScreen: Boolean,
    serverMenuOpen: Boolean,
): Boolean =
    info != null &&
        info.hasUpdate &&
        !info.isDismissed &&
        isMainScreen &&
        !serverMenuOpen

internal data class OptimisticFavoriteOverride(
    val serverId: String,
    val detail: ItemDetail,
    val isFavorite: Boolean,
    val createdAt: TimeMark = TimeSource.Monotonic.markNow(),
)

internal fun reconcileHomeWithRecentFavoriteOverrides(
    home: HomeData,
    overrides: Collection<OptimisticFavoriteOverride>,
): HomeData {
    var acc = home
    for (ov in overrides) {
        if (ov.serverId != home.activeServer.id) continue
        if (ov.createdAt.elapsedNow().inWholeMilliseconds > RECENT_FAVORITE_OVERRIDE_WINDOW_MS) continue
        val serverHasItem = acc.favoriteItems.any { it.id == ov.detail.id }
        if (ov.isFavorite && !serverHasItem) {
            acc = applyOptimisticFavorite(acc, ov.detail, isFavorite = true)
        } else if (!ov.isFavorite && serverHasItem) {
            acc = applyOptimisticFavorite(acc, ov.detail, isFavorite = false)
        }
    }
    return acc
}

internal fun applyOptimisticPlaybackProgress(
    home: HomeData,
    exit: PlaybackExitSnapshot,
): HomeData {
    val posMs = exit.positionMs.coerceAtLeast(0L)
    val durationMs = exit.durationMs?.takeIf { it > 0L }
    val percent = durationMs?.let { dur ->
        (posMs.toDouble() / dur.toDouble() * 100.0).coerceIn(0.0, 100.0)
    }
    val completed = percent != null && percent >= COMPLETED_THRESHOLD_PERCENT

    fun MediaCard.withUpdatedProgress(): MediaCard {
        val effectiveDur = durationMs ?: this.durationMs
        val effectivePct = percent ?: effectiveDur?.takeIf { it > 0L }?.let { dur ->
            (posMs.toDouble() / dur.toDouble() * 100.0).coerceIn(0.0, 100.0)
        } ?: this.playedPercentage
        return if (completed) {
            copy(resumePositionMs = 0L, playedPercentage = null, durationMs = effectiveDur)
        } else {
            copy(resumePositionMs = posMs, playedPercentage = effectivePct, durationMs = effectiveDur)
        }
    }

    val updatedFavorites = home.favoriteItems.map { card ->
        if (card.id == exit.itemId) card.withUpdatedProgress() else card
    }

    val updatedSections = home.latestSections.map { section ->
        section.copy(
            items = section.items.map { card ->
                if (card.id == exit.itemId) card.withUpdatedProgress() else card
            },
        )
    }

    val parentSeriesCard = exit.seriesId?.takeIf { it.isNotBlank() }?.let { sid ->
        home.favoriteItems.firstOrNull { it.id == sid }
            ?: home.latestSections.asSequence().flatMap { it.items.asSequence() }.firstOrNull { it.id == sid }
    }
    val resolvedSubtitle = exit.subtitle?.takeIf { it.isNotBlank() }
        ?: parentSeriesCard?.title?.takeIf { it.isNotBlank() }

    val existingResume = home.resumeItems.firstOrNull { it.id == exit.itemId }
    // When switching to a newer episode of the same series, replace the stale episode in Continue Watching.
    val otherResume = home.resumeItems.filterNot { card ->
        card.id == exit.itemId || (
            !completed &&
                posMs > 0L &&
                !resolvedSubtitle.isNullOrBlank() &&
                card.itemType.equals("Episode", ignoreCase = true) &&
                card.subtitle.equals(resolvedSubtitle, ignoreCase = true)
            )
    }

    val updatedResume = when {
        completed -> otherResume
        posMs <= 0L -> home.resumeItems
        existingResume != null -> listOf(existingResume.withUpdatedProgress()) + otherResume
        else -> {
            val fromFavorites = home.favoriteItems.firstOrNull { it.id == exit.itemId }
            val fromLatest = home.latestSections
                .asSequence()
                .flatMap { it.items.asSequence() }
                .firstOrNull { it.id == exit.itemId }
            val sourceCard = fromFavorites ?: fromLatest ?: exit.title?.takeIf { it.isNotBlank() }?.let { t ->
                MediaCard(
                    id = exit.itemId,
                    title = t,
                    subtitle = resolvedSubtitle,
                    itemType = exit.itemType ?: if (exit.seriesId != null) "Episode" else "Movie",
                    year = exit.year ?: parentSeriesCard?.year,
                    rating = exit.rating ?: parentSeriesCard?.rating,
                    posterUrl = exit.posterUrl ?: parentSeriesCard?.posterUrl,
                    backdropUrl = exit.backdropUrl ?: parentSeriesCard?.backdropUrl ?: exit.posterUrl ?: parentSeriesCard?.posterUrl,
                    playedPercentage = percent,
                    resumePositionMs = posMs,
                    durationMs = durationMs,
                )
            }
            if (sourceCard != null) {
                listOf(sourceCard.withUpdatedProgress()) + otherResume
            } else {
                home.resumeItems
            }
        }
    }

    return home.copy(
        resumeItems = updatedResume,
        favoriteItems = updatedFavorites,
        latestSections = updatedSections,
    )
}

internal fun applyOptimisticFavorite(
    home: HomeData,
    detail: ItemDetail,
    isFavorite: Boolean,
): HomeData {
    val withoutItem = home.favoriteItems.filterNot { it.id == detail.id }
    val updatedFavorites = if (!isFavorite) {
        withoutItem
    } else {
        val existingCard = home.favoriteItems.firstOrNull { it.id == detail.id }
            ?: home.resumeItems.firstOrNull { it.id == detail.id }
            ?: home.latestSections
                .asSequence()
                .flatMap { it.items.asSequence() }
                .firstOrNull { it.id == detail.id }
        val card = existingCard ?: MediaCard(
            id = detail.id,
            title = detail.title,
            subtitle = null,
            itemType = detail.itemType,
            year = detail.year,
            rating = detail.rating,
            posterUrl = detail.posterUrl,
            backdropUrl = detail.backdropUrl,
            playedPercentage = detail.playedPercentage,
            resumePositionMs = detail.resumePositionMs,
            durationMs = detail.durationMs,
        )
        listOf(card) + withoutItem
    }
    return home.copy(favoriteItems = updatedFavorites)
}

internal fun applyOptimisticPlayed(
    home: HomeData,
    detail: ItemDetail,
    isPlayed: Boolean,
): HomeData {
    if (!isPlayed) return home
    val clearedResume = home.resumeItems.filterNot { it.id == detail.id }
    fun MediaCard.clearProgressIfMatches(): MediaCard =
        if (id == detail.id) copy(resumePositionMs = 0L, playedPercentage = null) else this
    return home.copy(
        resumeItems = clearedResume,
        favoriteItems = home.favoriteItems.map { it.clearProgressIfMatches() },
        latestSections = home.latestSections.map { sec ->
            sec.copy(items = sec.items.map { it.clearProgressIfMatches() })
        },
    )
}

internal sealed interface AppScreen {
    data object Loading : AppScreen
    data class Connect(val existingServers: List<ServerProfile>) : AppScreen
    data class Main(val destination: TvDestination = TvDestination.HOME) : AppScreen
    data class Library(
        val library: MediaLibraryView,
        val returnTo: Main,
    ) : AppScreen

    data class Detail(
        val itemId: String,
        val returnTo: AppScreen,
        val refreshNonce: Int = 0,
    ) : AppScreen

    data class Person(
        val person: PersonCredit,
        val returnTo: AppScreen,
    ) : AppScreen

    data class Player(
        val itemId: String,
        val mediaSourceId: String?,
        val startPositionMs: Long,
        val returnTo: AppScreen,
        val initialEpisodeContext: EpisodePlaybackContext = EpisodePlaybackContext(),
        val initialCardMeta: PlaybackCardMeta = PlaybackCardMeta(),
    ) : AppScreen
}

internal fun resolvePlayerExitDestination(returnTo: AppScreen): AppScreen = when (returnTo) {
    is AppScreen.Detail -> returnTo.copy(refreshNonce = returnTo.refreshNonce + 1)
    else -> returnTo
}

@Composable
fun FramaApp(
    repository: EmbyRepository,
    lanIpProvider: () -> String?,
    playerEngine: PlayerEngine,
    sessionController: PlaybackSessionController,
    videoViewport: VideoViewportSlot,
    appUpdater: AppUpdater = NoOpAppUpdater,
    deviceCapabilities: DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(),
    appVersion: String = "0.1.1",
    backPressEvents: SharedFlow<Unit> = remember { MutableSharedFlow() },
    hostLifecycleEvents: SharedFlow<HostLifecycleEvent> = remember { MutableSharedFlow() },
    onActiveServerChanged: suspend () -> Unit = {},
    onRequestExitApp: () -> Unit = {},
) {
    FramaTheme {
        val scope = rememberCoroutineScope()
        val coreVer = remember(repository) { repository.coreVersion() }
        val profileCoordinator = remember(repository) { ProfileSessionCoordinator(repository) }
        var screen by remember { mutableStateOf<AppScreen>(AppScreen.Loading) }
        var latestHome by remember { mutableStateOf<HomeData?>(null) }
        var latestServers by remember { mutableStateOf<List<ServerProfile>>(emptyList()) }
        var latestProfiles by remember { mutableStateOf<List<UserProfile>>(emptyList()) }
        var appPreferences by remember { mutableStateOf(AppPreferences()) }
        var searchHistory by remember { mutableStateOf<List<String>>(emptyList()) }
        var searchSession by remember { mutableStateOf(SearchBrowseSessionState()) }
        var homeNeedsRefresh by remember { mutableStateOf(false) }
        var statusError by remember { mutableStateOf<String?>(null) }
        var successToastMessage by remember { mutableStateOf<String?>(null) }
        var availableAutoUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
        var showAutoUpdatePrompt by remember { mutableStateOf(false) }
        var autoUpdateCheckTriggered by remember { mutableStateOf(false) }
        var autoStartUpdateNonce by remember { mutableStateOf(0L) }

        val homeListState = rememberLazyListState()
        val homeBrowseSession = remember { HomeBrowseSessionState() }
        val librarySessions = remember { mutableStateMapOf<String, LibraryBrowseSessionState>() }
        val hubPreviewCache = remember { mutableStateMapOf<String, List<MediaCard>>() }
        val hubTotalCountCache = remember { mutableStateMapOf<String, Int>() }
        val personSessions = remember { mutableStateMapOf<String, PersonBrowseSessionState>() }
        var lastFocusedLibraryId by remember { mutableStateOf<String?>(null) }
        val recentFavoriteOverrides = remember { mutableStateMapOf<String, OptimisticFavoriteOverride>() }

        fun invalidateLibrarySessionItems() {
            librarySessions.keys.toList().forEach { k ->
                val prev = librarySessions[k] ?: return@forEach
                librarySessions[k] = prev.copy(
                    items = emptyList(),
                    totalCount = 0,
                    firstVisibleItemIndex = 0,
                    firstVisibleItemScrollOffset = 0,
                )
            }
            hubPreviewCache.clear()
            hubTotalCountCache.clear()
        }
        var railHasFocus by remember { mutableStateOf(false) }
        var mainExitPromptArmed by remember { mutableStateOf(false) }
        var serverMenuOpen by remember { mutableStateOf(false) }
        var libraryBackHandler by remember { mutableStateOf<(() -> Boolean)?>(null) }
        var detailBackHandler by remember { mutableStateOf<(() -> Boolean)?>(null) }
        var searchBackHandler by remember { mutableStateOf<(() -> Boolean)?>(null) }
        val railFocusRequesters = remember {
            TvDestination.entries.associateWith { FocusRequester() }
        }
        val serverPillFocusRequester = remember { FocusRequester() }
        val homeFirstShelfFocus = remember { FocusRequester() }
        val hubFirstRailFocus = remember { FocusRequester() }
        val searchInputFocus = remember { FocusRequester() }
        val settingsFirstCategoryFocus = remember { FocusRequester() }

        suspend fun reloadHome(
            silent: Boolean = false,
            targetDestination: TvDestination = TvDestination.HOME,
        ) {
            if (!silent) {
                statusError = null
            }
            runCatching {
                val profiles = runCatching { repository.listProfiles() }.getOrDefault(latestProfiles)
                latestProfiles = profiles
                val servers = repository.listServers()
                if (servers.isEmpty()) {
                    latestServers = emptyList()
                    latestHome = null
                    searchSession = SearchBrowseSessionState()
                    homeNeedsRefresh = false
                    // Always clear process-scoped image auth so an empty/new profile never retains
                    // the previous member's token or serverId.
                    onActiveServerChanged()
                    AppScreen.Connect(emptyList())
                } else {
                    if (!silent) {
                        onActiveServerChanged()
                    }
                    val fetchedHome = repository.getHomeData()
                    val prevSrv = latestHome?.activeServer
                    if (prevSrv?.id != fetchedHome.activeServer.id || prevSrv?.baseUrl != fetchedHome.activeServer.baseUrl) {
                        librarySessions.clear()
                        hubPreviewCache.clear()
                        hubTotalCountCache.clear()
                        personSessions.clear()
                        lastFocusedLibraryId = null
                        recentFavoriteOverrides.clear()
                        searchSession = SearchBrowseSessionState(serverId = fetchedHome.activeServer.id)
                        homeBrowseSession.resetIfServerChanged(fetchedHome.activeServer.id)
                    }
                    // Guard against short-lived reverse-proxy cache returning stale favorites right after toggle.
                    recentFavoriteOverrides.entries.removeAll { (_, ov) ->
                        ov.createdAt.elapsedNow().inWholeMilliseconds > RECENT_FAVORITE_OVERRIDE_WINDOW_MS
                    }
                    val home = reconcileHomeWithRecentFavoriteOverrides(fetchedHome, recentFavoriteOverrides.values)
                    latestServers = servers
                    latestHome = home
                    homeNeedsRefresh = false
                    AppScreen.Main(targetDestination)
                }
            }.onSuccess { next ->
                if (!silent || next is AppScreen.Connect) {
                    screen = next
                }
            }.onFailure { err ->
                if (!silent) {
                    statusError = err.message ?: "无法连接影视服务器"
                    latestProfiles = runCatching { repository.listProfiles() }.getOrDefault(latestProfiles)
                    val servers = runCatching { repository.listServers() }.getOrDefault(emptyList())
                    latestServers = servers
                    if (servers.isEmpty()) {
                        latestHome = null
                        onActiveServerChanged()
                    }
                    screen = AppScreen.Connect(servers)
                }
            }
        }

        fun switchProfileAndReload(
            profileId: String,
            fallbackDestination: TvDestination = TvDestination.SETTINGS,
        ) {
            scope.launch {
                sessionController.finishSession(releaseEngine = true)
                screen = AppScreen.Loading
                runCatching { profileCoordinator.switchAndLoadProfile(profileId) }
                    .onSuccess { outcome ->
                        latestProfiles = outcome.profiles
                        appPreferences = outcome.preferences
                        playerEngine.setBufferPreset(outcome.preferences.defaultBufferPreset)
                        playerEngine.applySubtitleAppearance(outcome.preferences.subtitleAppearance)
                        playerEngine.setAssLibassEnabled(outcome.preferences.enableAssLibass)
                        playerEngine.setAutoFrameRateEnabled(outcome.preferences.enableAutoFrameRate)
                        librarySessions.clear()
                        personSessions.clear()
                        lastFocusedLibraryId = null
                        searchSession = SearchBrowseSessionState()
                        reloadHome(silent = false, targetDestination = TvDestination.HOME)
                    }
                    .onFailure { err ->
                        statusError = err.message ?: "切换成员空间失败"
                        reloadHome(silent = false, targetDestination = fallbackDestination)
                    }
            }
        }

        fun createProfileAndReload(profileName: String) {
            scope.launch {
                sessionController.finishSession(releaseEngine = true)
                screen = AppScreen.Loading
                runCatching { profileCoordinator.createAndSwitchProfile(profileName) }
                    .onSuccess { outcome ->
                        latestProfiles = outcome.profiles
                        appPreferences = outcome.preferences
                        playerEngine.setBufferPreset(outcome.preferences.defaultBufferPreset)
                        playerEngine.applySubtitleAppearance(outcome.preferences.subtitleAppearance)
                        playerEngine.setAssLibassEnabled(outcome.preferences.enableAssLibass)
                        playerEngine.setAutoFrameRateEnabled(outcome.preferences.enableAutoFrameRate)
                        librarySessions.clear()
                        personSessions.clear()
                        lastFocusedLibraryId = null
                        searchSession = SearchBrowseSessionState()
                        reloadHome(silent = false, targetDestination = TvDestination.HOME)
                    }
                    .onFailure { err ->
                        statusError = err.message ?: "创建成员空间失败"
                        reloadHome(silent = false, targetDestination = TvDestination.SETTINGS)
                    }
            }
        }

        fun persistPreferences(updated: AppPreferences) {
            appPreferences = updated
            playerEngine.setBufferPreset(updated.defaultBufferPreset)
            playerEngine.applySubtitleAppearance(updated.subtitleAppearance)
            playerEngine.setAssLibassEnabled(updated.enableAssLibass)
            playerEngine.setAutoFrameRateEnabled(updated.enableAutoFrameRate)
            scope.launch {
                runCatching { repository.saveAppPreferences(updated) }
                    .onSuccess { normalized ->
                        appPreferences = normalized
                        playerEngine.setBufferPreset(normalized.defaultBufferPreset)
                        playerEngine.applySubtitleAppearance(normalized.subtitleAppearance)
                        playerEngine.setAssLibassEnabled(normalized.enableAssLibass)
                        playerEngine.setAutoFrameRateEnabled(normalized.enableAutoFrameRate)
                    }
            }
        }

        LaunchedEffect(repository) {
            val loadedPrefs = runCatching { repository.getAppPreferences() }
                .getOrDefault(AppPreferences())
            appPreferences = loadedPrefs
            playerEngine.setBufferPreset(loadedPrefs.defaultBufferPreset)
            playerEngine.applySubtitleAppearance(loadedPrefs.subtitleAppearance)
            playerEngine.setAssLibassEnabled(loadedPrefs.enableAssLibass)
            playerEngine.setAutoFrameRateEnabled(loadedPrefs.enableAutoFrameRate)
            reloadHome(silent = false)
        }

        // Disarm main-shell exit prompt after 2.5 seconds.
        LaunchedEffect(mainExitPromptArmed) {
            if (mainExitPromptArmed) {
                delay(2_500L)
                mainExitPromptArmed = false
            }
        }

        // Auto-dismiss non-blocking success toast after 2.5 seconds.
        LaunchedEffect(successToastMessage) {
            if (successToastMessage != null) {
                delay(2_500L)
                successToastMessage = null
            }
        }

        // Silently sync Home resume items after returning from video playback (zero loading flicker).
        LaunchedEffect(screen, homeNeedsRefresh) {
            if (screen == AppScreen.Main(TvDestination.HOME) && homeNeedsRefresh) {
                sessionController.awaitFinalization(timeoutMs = 2_000L)
                reloadHome(silent = true)
            }
        }

        // Delayed silent startup update check (runs at most once per process launch after Home settles;
        // never blocks first frame, never interrupts video playback, and fails silently when offline).
        LaunchedEffect(repository, latestHome?.activeServer?.id) {
            if (autoUpdateCheckTriggered || latestHome == null) return@LaunchedEffect
            autoUpdateCheckTriggered = true
            delay(AUTO_UPDATE_STARTUP_DELAY_MS)
            if (!appPreferences.autoCheckUpdate) return@LaunchedEffect
            val info = runCatching {
                repository.checkAppUpdateAuto(
                    currentVersion = appVersion,
                    preferredAbi = appUpdater.preferredAbi,
                )
            }.getOrNull()
            if (info != null && info.hasUpdate) {
                availableAutoUpdate = info
                if (shouldShowAutoUpdatePrompt(info, screen is AppScreen.Main, serverMenuOpen)) {
                    showAutoUpdatePrompt = true
                }
            }
        }

        // Route system Back events consistently across Main shell, popovers, sub-pages, and Connect screen.
        LaunchedEffect(backPressEvents) {
            backPressEvents.collect {
                if (showAutoUpdatePrompt) {
                    showAutoUpdatePrompt = false
                    scope.launch {
                        delay(25L)
                        val target = when (val cur = screen) {
                            is AppScreen.Main -> when (cur.destination) {
                                TvDestination.HOME -> homeFirstShelfFocus
                                TvDestination.LIBRARIES -> hubFirstRailFocus
                                TvDestination.SEARCH -> searchInputFocus
                                TvDestination.SETTINGS -> settingsFirstCategoryFocus
                            }
                            else -> null
                        }
                        target?.let { runCatching { it.requestFocus() } }
                    }
                    return@collect
                }
                when (val cur = screen) {
                    is AppScreen.Player -> Unit // handled inside PlayerScreen
                    is AppScreen.Detail -> {
                        if (detailBackHandler?.invoke() != true) {
                            screen = cur.returnTo
                        }
                    }
                    is AppScreen.Person -> screen = cur.returnTo
                    is AppScreen.Library -> {
                        if (libraryBackHandler?.invoke() != true) {
                            screen = cur.returnTo
                        }
                    }
                    is AppScreen.Connect -> {
                        if (cur.existingServers.isNotEmpty()) {
                            scope.launch {
                                screen = AppScreen.Loading
                                reloadHome(silent = false)
                            }
                        } else {
                            onRequestExitApp()
                        }
                    }
                    is AppScreen.Main -> {
                        if (serverMenuOpen) {
                            serverMenuOpen = false
                            scope.launch {
                                delay(25L)
                                runCatching { serverPillFocusRequester.requestFocus() }
                            }
                            return@collect
                        }
                        if (cur.destination == TvDestination.SEARCH && searchBackHandler?.invoke() == true) {
                            return@collect
                        }
                        when (resolveMainBackAction(cur.destination, railHasFocus, mainExitPromptArmed)) {
                            MainBackAction.FOCUS_RAIL -> {
                                mainExitPromptArmed = false
                                if (cur.destination == TvDestination.HOME) {
                                    scope.launch {
                                        runCatching { homeListState.animateScrollToItem(0) }
                                    }
                                }
                                runCatching { railFocusRequesters.getValue(cur.destination).requestFocus() }
                            }
                            MainBackAction.SWITCH_TO_HOME_RAIL -> {
                                mainExitPromptArmed = false
                                screen = AppScreen.Main(TvDestination.HOME)
                                scope.launch {
                                    delay(40L)
                                    runCatching { railFocusRequesters.getValue(TvDestination.HOME).requestFocus() }
                                }
                            }
                            MainBackAction.ARM_EXIT_PROMPT -> {
                                mainExitPromptArmed = true
                            }
                            MainBackAction.EXIT_APP -> {
                                mainExitPromptArmed = false
                                onRequestExitApp()
                            }
                        }
                    }
                    AppScreen.Loading -> {
                        if (latestServers.isNotEmpty()) {
                            screen = AppScreen.Connect(latestServers)
                        } else {
                            onRequestExitApp()
                        }
                    }
                }
            }
        }

        // Full-bleed root container: each screen applies its own 5% overscan safe padding to foreground content
        // while allowing backdrops, top navigation gradients, and video playback to bleed edge-to-edge.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(FramaTokens.Background),
        ) {
            when (val current = screen) {
                AppScreen.Loading -> {
                    HomeCinemaSkeleton()
                }

                is AppScreen.Connect -> {
                    ConnectServerScreen(
                        existingServers = current.existingServers,
                        profiles = latestProfiles,
                        initialError = statusError,
                        repository = repository,
                        lanIpProvider = lanIpProvider,
                        onLoggedIn = {
                            scope.launch {
                                screen = AppScreen.Loading
                                reloadHome(silent = false)
                            }
                        },
                        onSelectExisting = { serverId ->
                            scope.launch {
                                screen = AppScreen.Loading
                                runCatching { repository.switchActiveServer(serverId) }
                                reloadHome(silent = false)
                            }
                        },
                        onSwitchProfile = { profileId ->
                            switchProfileAndReload(profileId, fallbackDestination = TvDestination.HOME)
                        },
                    )
                }

                is AppScreen.Main -> {
                    val homeData = latestHome
                    if (homeData == null) {
                        HomeCinemaSkeleton()
                    } else {
                        TvNavigationShell(
                            activeDestination = current.destination,
                            activeServerName = homeData.activeServer.name,
                            activeServerKind = homeData.activeServer.serverKind,
                            activeServerId = homeData.activeServer.id,
                            servers = latestServers,
                            serverMenuOpen = serverMenuOpen,
                            railFocusRequesters = railFocusRequesters,
                            serverPillFocusRequester = serverPillFocusRequester,
                            downFocusTarget = when (current.destination) {
                                TvDestination.HOME -> homeFirstShelfFocus
                                TvDestination.LIBRARIES -> hubFirstRailFocus
                                TvDestination.SEARCH -> searchInputFocus
                                TvDestination.SETTINGS -> settingsFirstCategoryFocus
                            },
                            exitPromptArmed = mainExitPromptArmed,
                            settingsHasUpdateBadge = availableAutoUpdate?.hasUpdate == true,
                            onRailFocusChanged = { focused ->
                                railHasFocus = focused
                                if (!focused) mainExitPromptArmed = false
                            },
                            onSelectDestination = { dest ->
                                mainExitPromptArmed = false
                                serverMenuOpen = false
                                screen = AppScreen.Main(dest)
                            },
                            onToggleServerMenu = { open ->
                                mainExitPromptArmed = false
                                serverMenuOpen = open
                            },
                            onSelectServer = { serverId ->
                                serverMenuOpen = false
                                scope.launch {
                                    screen = AppScreen.Loading
                                    runCatching { repository.switchActiveServer(serverId) }
                                    reloadHome(silent = false, targetDestination = TvDestination.HOME)
                                }
                            },
                            onManageServers = {
                                serverMenuOpen = false
                                screen = AppScreen.Main(TvDestination.SETTINGS)
                            },
                        ) {
                            when (current.destination) {
                                TvDestination.HOME -> {
                                    HomeOverviewScreen(
                                        home = homeData,
                                        listState = homeListState,
                                        browseSession = homeBrowseSession,
                                        firstShelfFocusRequester = homeFirstShelfFocus,
                                        onOpenLibrary = { lib ->
                                            screen = AppScreen.Library(library = lib, returnTo = current)
                                        },
                                        onOpenItem = { card ->
                                            screen = AppScreen.Detail(itemId = card.id, returnTo = current)
                                        },
                                        onQuickPlayItem = { card ->
                                            screen = AppScreen.Player(
                                                itemId = card.id,
                                                mediaSourceId = null,
                                                startPositionMs = card.resumePositionMs,
                                                returnTo = current,
                                                initialCardMeta = PlaybackCardMeta(
                                                    title = card.title,
                                                    subtitle = card.subtitle,
                                                    itemType = card.itemType,
                                                    year = card.year,
                                                    rating = card.rating,
                                                    posterUrl = card.posterUrl,
                                                    backdropUrl = card.backdropUrl,
                                                ),
                                            )
                                        },
                                    )
                                }

                                TvDestination.LIBRARIES -> {
                                    val activeSrvId = homeData.activeServer.id
                                    val prefix = "$activeSrvId:"
                                    val cachedCounts = remember(
                                        librarySessions.toMap(),
                                        hubTotalCountCache.toMap(),
                                        activeSrvId,
                                    ) {
                                        buildMap {
                                            hubTotalCountCache.entries
                                                .filter { it.key.startsWith(prefix) && it.value > 0 }
                                                .forEach { put(it.key.removePrefix(prefix), it.value) }
                                            librarySessions.entries
                                                .filter { it.key.startsWith(prefix) && it.value.totalCount > 0 }
                                                .forEach { put(it.key.removePrefix(prefix), it.value.totalCount) }
                                        }
                                    }
                                    val cachedPreviews = remember(
                                        librarySessions.toMap(),
                                        hubPreviewCache.toMap(),
                                        activeSrvId,
                                    ) {
                                        buildMap {
                                            hubPreviewCache.entries
                                                .filter { it.key.startsWith(prefix) }
                                                .forEach { put(it.key.removePrefix(prefix), it.value) }
                                            librarySessions.entries
                                                .filter { it.key.startsWith(prefix) && it.value.items.isNotEmpty() }
                                                .forEach { put(it.key.removePrefix(prefix), it.value.items.take(HUB_PREVIEW_MAX_ITEMS)) }
                                        }
                                    }
                                    LibrariesHubScreen(
                                        serverName = homeData.activeServer.name,
                                        libraries = homeData.libraries,
                                        latestSections = homeData.latestSections,
                                        cachedLibraryCounts = cachedCounts,
                                        cachedLibraryPreviews = cachedPreviews,
                                        lastFocusedLibraryId = lastFocusedLibraryId,
                                        firstRailFocusRequester = hubFirstRailFocus,
                                        onLibraryFocused = { libId -> lastFocusedLibraryId = libId },
                                        onLoadLibraryPreview = { lib ->
                                            val cacheKey = "$activeSrvId:${lib.id}"
                                            if (cacheKey !in hubPreviewCache) {
                                                val paged = runCatching {
                                                    repository.getLibraryItems(
                                                        buildLibraryQuery(
                                                            parentId = lib.id,
                                                            startIndex = 0,
                                                            sortOption = LibrarySortOption.RECENT,
                                                            sortAscending = LibrarySortOption.RECENT.defaultAscending,
                                                            filterOption = LibraryFilterOption.ALL,
                                                            yearBucket = LibraryYearBucket.ALL,
                                                            collectionType = lib.collectionType,
                                                        ).copy(limit = HUB_PREVIEW_MAX_ITEMS),
                                                    )
                                                }.getOrNull()
                                                hubPreviewCache[cacheKey] = paged?.items?.take(HUB_PREVIEW_MAX_ITEMS).orEmpty()
                                                if (paged != null && paged.totalCount > 0) {
                                                    hubTotalCountCache[cacheKey] = paged.totalCount
                                                }
                                            }
                                        },
                                        onOpenLibrary = { lib ->
                                            lastFocusedLibraryId = lib.id
                                            screen = AppScreen.Library(library = lib, returnTo = current)
                                        },
                                        onOpenItem = { card ->
                                            screen = AppScreen.Detail(itemId = card.id, returnTo = current)
                                        },
                                    )
                                }

                                TvDestination.SEARCH -> {
                                    val quickDiscover = remember(homeData) {
                                        (homeData.favoriteItems + homeData.latestSections.flatMap { it.items })
                                            .distinctBy { it.id }
                                            .take(10)
                                    }
                                    SearchScreen(
                                        activeServerId = homeData.activeServer.id,
                                        activeServerName = homeData.activeServer.name,
                                        repository = repository,
                                        history = searchHistory,
                                        quickDiscoverCards = quickDiscover,
                                        session = searchSession,
                                        firstInputFocusRequester = searchInputFocus,
                                        onSessionChange = { searchSession = it },
                                        onUpdateHistory = { searchHistory = it },
                                        onRegisterBackHandler = { handler -> searchBackHandler = handler },
                                        onOpenItem = { card ->
                                            screen = AppScreen.Detail(itemId = card.id, returnTo = current)
                                        },
                                    )
                                }

                                TvDestination.SETTINGS -> {
                                    SettingsScreen(
                                        appVersion = appVersion,
                                        coreVersion = coreVer,
                                        activeServer = homeData.activeServer,
                                        servers = latestServers,
                                        preferences = appPreferences,
                                        repository = repository,
                                        appUpdater = appUpdater,
                                        deviceCapabilities = deviceCapabilities,
                                        railHasFocus = railHasFocus,
                                        firstCategoryFocusRequester = settingsFirstCategoryFocus,
                                        initialAutoUpdate = availableAutoUpdate,
                                        autoStartUpdateNonce = autoStartUpdateNonce,
                                        onUpdateStateSynced = { synced ->
                                            availableAutoUpdate = synced?.takeIf { it.hasUpdate }
                                        },
                                        onSwitchServer = { serverId ->
                                            scope.launch {
                                                screen = AppScreen.Loading
                                                runCatching { repository.switchActiveServer(serverId) }
                                                reloadHome(silent = false, targetDestination = TvDestination.HOME)
                                            }
                                        },
                                        onRemoveServer = { serverId ->
                                            scope.launch {
                                                screen = AppScreen.Loading
                                                runCatching { repository.removeServer(serverId) }
                                                reloadHome(silent = false, targetDestination = TvDestination.HOME)
                                            }
                                        },
                                        onAddServer = {
                                            screen = AppScreen.Connect(latestServers)
                                        },
                                        onSelectEndpoint = { serverId, rawUrl ->
                                            scope.launch {
                                                screen = AppScreen.Loading
                                                runCatching { repository.selectServerEndpoint(serverId, rawUrl) }
                                                reloadHome(silent = false, targetDestination = TvDestination.SETTINGS)
                                            }
                                        },
                                        onUpdateServerProxy = { serverId, proxyUrl ->
                                            val updated = repository.updateServerProxy(serverId, proxyUrl)
                                            latestServers = latestServers.map { srv ->
                                                if (srv.id == updated.id) updated else srv
                                            }
                                            latestHome = latestHome?.let { home ->
                                                if (home.activeServer.id == updated.id) {
                                                    home.copy(activeServer = updated)
                                                } else {
                                                    home
                                                }
                                            }
                                            homeNeedsRefresh = true
                                            // Immediately refresh Android image/player active auth snapshot so
                                            // subsequent poster/media loads adopt the updated proxy without restart.
                                            onActiveServerChanged()
                                            updated
                                        },
                                        onUpdatePreferences = { updated ->
                                            persistPreferences(updated)
                                        },
                                        onSwitchProfile = { profileId ->
                                            switchProfileAndReload(profileId, fallbackDestination = TvDestination.SETTINGS)
                                        },
                                        onCreateProfile = { profileName ->
                                            createProfileAndReload(profileName)
                                        },
                                        onSuccessToast = { msg ->
                                            successToastMessage = msg
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                is AppScreen.Library -> {
                    val activeSrv = latestHome?.activeServer
                    val activeSrvId = activeSrv?.id.orEmpty()
                    val sessionKey = "$activeSrvId:${current.library.id}"
                    LibraryScreen(
                        library = current.library,
                        repository = repository,
                        serverKind = activeSrv?.serverKind ?: ServerKind.EMBY,
                        savedSession = librarySessions[sessionKey],
                        onSessionChanged = { updated ->
                            // Bound session cache to 3 libraries & <= 240 items per library to protect 3GB Sony TVs.
                            val bounded = if (updated.items.size > 240) {
                                updated.copy(items = emptyList(), firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 0)
                            } else {
                                updated
                            }
                            if (sessionKey !in librarySessions && librarySessions.size >= 3) {
                                librarySessions.keys.firstOrNull()?.let { librarySessions.remove(it) }
                            }
                            librarySessions[sessionKey] = bounded
                        },
                        onRegisterBackHandler = { handler -> libraryBackHandler = handler },
                        onBack = { screen = current.returnTo },
                        onOpenItem = { card ->
                            screen = AppScreen.Detail(itemId = card.id, returnTo = current)
                        },
                    )
                }

                is AppScreen.Detail -> {
                    val activeKind = latestHome?.activeServer?.serverKind ?: ServerKind.EMBY
                    val activeCapabilities = remember(repository, activeKind) {
                        repository.getBackendCapabilities(activeKind)
                    }
                    DetailScreen(
                        itemId = current.itemId,
                        repository = repository,
                        capabilities = activeCapabilities,
                        refreshKey = current.refreshNonce,
                        beforeReload = {
                            if (current.refreshNonce > 0) {
                                sessionController.awaitFinalization(timeoutMs = 2_000L)
                            }
                        },
                        onBack = { screen = current.returnTo },
                        onRegisterBackHandler = { handler -> detailBackHandler = handler },
                        onPlayItem = { targetId, sourceId, startPosMs, initialEpisodeContext, cardMeta ->
                            screen = AppScreen.Player(
                                itemId = targetId,
                                mediaSourceId = sourceId,
                                startPositionMs = startPosMs,
                                returnTo = current,
                                initialEpisodeContext = initialEpisodeContext,
                                initialCardMeta = cardMeta,
                            )
                        },
                        onOpenPerson = { person ->
                            screen = AppScreen.Person(person = person, returnTo = current)
                        },
                        onFavoriteChanged = { updatedDetail, isFav ->
                            val curSrvId = latestHome?.activeServer?.id
                            if (!curSrvId.isNullOrBlank()) {
                                recentFavoriteOverrides[updatedDetail.id] = OptimisticFavoriteOverride(
                                    serverId = curSrvId,
                                    detail = updatedDetail,
                                    isFavorite = isFav,
                                )
                            }
                            latestHome = latestHome?.let { applyOptimisticFavorite(it, updatedDetail, isFav) }
                            invalidateLibrarySessionItems()
                            homeNeedsRefresh = true
                            successToastMessage = if (isFav) "已加入收藏" else "已取消收藏"
                        },
                        onPlayedChanged = { updatedDetail, isPlayed ->
                            latestHome = latestHome?.let { applyOptimisticPlayed(it, updatedDetail, isPlayed) }
                            invalidateLibrarySessionItems()
                            homeNeedsRefresh = true
                            successToastMessage = if (isPlayed) "已标记为已看" else "已重置为未看"
                        },
                        onMetadataMutated = {
                            homeNeedsRefresh = true
                        },
                    )
                }

                is AppScreen.Person -> {
                    val activeSrvId = latestHome?.activeServer?.id.orEmpty()
                    val personKey = "$activeSrvId:${current.person.id}"
                    PersonItemsScreen(
                        person = current.person,
                        repository = repository,
                        savedSession = personSessions[personKey],
                        onSessionChanged = { updated ->
                            if (personKey !in personSessions && personSessions.size >= 3) {
                                personSessions.keys.firstOrNull()?.let { personSessions.remove(it) }
                            }
                            personSessions[personKey] = updated
                        },
                        onBack = { screen = current.returnTo },
                        onOpenItem = { card ->
                            screen = AppScreen.Detail(itemId = card.id, returnTo = current)
                        },
                    )
                }

                is AppScreen.Player -> {
                    val activeCapabilities = remember(latestHome?.activeServer?.serverKind) {
                        latestHome?.activeServer?.serverKind?.let { repository.getBackendCapabilities(it) }
                            ?: BackendCapabilities()
                    }
                    PlayerScreen(
                        itemId = current.itemId,
                        initialMediaSourceId = current.mediaSourceId,
                        initialStartPositionMs = current.startPositionMs,
                        initialEpisodeContext = current.initialEpisodeContext,
                        initialCardMeta = current.initialCardMeta,
                        autoPlayNextEpisode = appPreferences.autoPlayNextEpisode,
                        autoSkipIntro = appPreferences.autoSkipIntro,
                        capabilities = activeCapabilities,
                        deviceCapabilities = deviceCapabilities,
                        onBufferPresetSelected = { preset ->
                            persistPreferences(appPreferences.copy(defaultBufferPreset = preset))
                        },
                        onSubtitleAppearanceChanged = { appearance ->
                            persistPreferences(appPreferences.copy(subtitleAppearance = appearance))
                        },
                        onAssLibassEnabledChanged = { enabled ->
                            persistPreferences(appPreferences.copy(enableAssLibass = enabled))
                        },
                        repository = repository,
                        engine = playerEngine,
                        sessionController = sessionController,
                        videoViewport = videoViewport,
                        backPressEvents = backPressEvents,
                        hostLifecycleEvents = hostLifecycleEvents,
                        onExit = { snapshot ->
                            if (snapshot != null) {
                                latestHome = latestHome?.let { applyOptimisticPlaybackProgress(it, snapshot) }
                                invalidateLibrarySessionItems()
                            }
                            homeNeedsRefresh = true
                            screen = resolvePlayerExitDestination(current.returnTo)
                        },
                    )
                }
            }

            if (showAutoUpdatePrompt) {
                availableAutoUpdate?.takeIf { it.hasUpdate }?.let { pendingUpdate ->
                    AutoUpdatePromptOverlay(
                        update = pendingUpdate,
                        onUpdateNow = {
                            showAutoUpdatePrompt = false
                            autoStartUpdateNonce += 1L
                            screen = AppScreen.Main(TvDestination.SETTINGS)
                        },
                        onRemindLater = {
                            showAutoUpdatePrompt = false
                            scope.launch {
                                delay(25L)
                                if (screen is AppScreen.Main) {
                                    runCatching { homeFirstShelfFocus.requestFocus() }
                                }
                            }
                        },
                        onIgnoreVersion = {
                            showAutoUpdatePrompt = false
                            availableAutoUpdate = pendingUpdate.copy(isDismissed = true)
                            scope.launch {
                                runCatching { repository.dismissAppUpdate(pendingUpdate.latestVersion) }
                                delay(25L)
                                if (screen is AppScreen.Main) {
                                    runCatching { homeFirstShelfFocus.requestFocus() }
                                }
                            }
                        },
                    )
                }
            }

            successToastMessage?.let { toast ->
                CinemaSuccessToast(
                    message = toast,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(
                            end = FramaTokens.OverscanHorizontal,
                            bottom = FramaTokens.OverscanVertical + 6.dp,
                        ),
                )
            }
        }
    }
}

/**
 * TV-safe fallback screen shown when host credential storage (e.g. AndroidKeyStore) is
 * transiently unavailable at startup, preserving all existing keys/bookmarks and letting the
 * user retry initialization with D-pad focus (P2-B). Always redacts raw error details.
 */
@Composable
fun FramaStartupRecoveryScreen(
    errorMessage: String?,
    onRetry: () -> Unit,
    onExit: () -> Unit,
) {
    FramaTheme {
        val retryFocus = remember { FocusRequester() }
        val sanitizedDetail = remember(errorMessage) {
            errorMessage?.let { redactSensitiveText(it).trim() }?.takeIf { it.isNotEmpty() }
        }
        LaunchedEffect(sanitizedDetail) {
            if (sanitizedDetail != null) {
                runCatching { retryFocus.requestFocus() }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(FramaTokens.Background)
                .padding(horizontal = FramaTokens.OverscanHorizontal, vertical = FramaTokens.OverscanVertical),
            contentAlignment = Alignment.Center,
        ) {
            if (sanitizedDetail != null) {
                val cardShape = RoundedCornerShape(FramaTokens.PanelCorner)
                Column(
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .clip(cardShape)
                        .background(FramaTokens.Surface)
                        .border(1.dp, FramaTokens.Hairline, cardShape)
                        .padding(28.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    horizontalAlignment = Alignment.Start,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FramaVectorIcon(
                            kind = FramaIconKind.SHIELD,
                            tint = FramaTokens.AccentGold,
                            size = 24.dp,
                        )
                        Text(
                            text = "安全凭据存储暂不可用",
                            style = MaterialTheme.typography.headlineMedium,
                            color = FramaTokens.TextPrimary,
                        )
                    }
                    Text(
                        text = "已完整保留全部服务器配置、观看进度与加密密钥（绝不会清空登录态）。请稍后重试启动或重启电视。",
                        style = MaterialTheme.typography.bodyLarge,
                        color = FramaTokens.TextSecondary,
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(FramaTokens.SurfaceElevated)
                            .border(1.dp, FramaTokens.HairlineSubtle, RoundedCornerShape(10.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = sanitizedDetail,
                            style = MaterialTheme.typography.bodyMedium,
                            color = FramaTokens.Error,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CinemaActionButton(
                            text = "重新尝试",
                            icon = FramaIconKind.REFRESH,
                            primary = true,
                            modifier = Modifier.focusRequester(retryFocus),
                            onClick = onRetry,
                        )
                        CinemaActionButton(
                            text = "退出应用",
                            primary = false,
                            onClick = onExit,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AutoUpdatePromptOverlay(
    update: AppUpdateInfo,
    onUpdateNow: () -> Unit,
    onRemindLater: () -> Unit,
    onIgnoreVersion: () -> Unit,
) {
    val updateNowFocus = remember { FocusRequester() }
    val remindLaterFocus = remember { FocusRequester() }
    val ignoreFocus = remember { FocusRequester() }

    LaunchedEffect(update.latestVersion) {
        for (attempt in 0 until 6) {
            withFrameNanos { }
            if (runCatching { updateNowFocus.requestFocus() }.isSuccess) break
            delay(25L)
        }
    }

    val cardShape = RoundedCornerShape(FramaTokens.PanelCorner)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xC2050508))
            .padding(horizontal = FramaTokens.OverscanHorizontal, vertical = FramaTokens.OverscanVertical),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .clip(cardShape)
                .background(FramaTokens.Surface)
                .border(1.dp, FramaTokens.AccentGold.copy(alpha = 0.42f), cardShape)
                .padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FramaVectorIcon(
                    kind = FramaIconKind.UPDATE,
                    tint = FramaTokens.AccentGold,
                    size = 24.dp,
                )
                Text(
                    text = "发现新版本 ${update.latestVersion}",
                    style = MaterialTheme.typography.headlineMedium,
                    color = FramaTokens.TextPrimary,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CinemaBadge(text = "当前 v${update.currentVersion}")
                CinemaBadge(text = update.sourceLabel, accent = true)
                update.apkSizeBytes?.takeIf { it > 0L }?.let { bytes ->
                    CinemaBadge(text = formatUpdateOverlayBytes(bytes))
                }
                if (!update.apkSha256.isNullOrBlank()) {
                    CinemaBadge(text = "SHA-256 校验")
                }
            }

            val notes = update.notesPreview?.takeIf { it.isNotBlank() }
                ?: "已验证官方签名与 SHA-256 摘要，点击立即更新自动下载并安装。"
            Text(
                text = notes,
                style = MaterialTheme.typography.bodyLarge,
                color = FramaTokens.TextSecondary,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CinemaActionButton(
                    text = "立即更新",
                    icon = FramaIconKind.UPDATE,
                    primary = true,
                    modifier = Modifier
                        .focusRequester(updateNowFocus)
                        .focusProperties {
                            up = updateNowFocus
                            down = updateNowFocus
                            left = updateNowFocus
                            right = remindLaterFocus
                        },
                    onClick = onUpdateNow,
                )
                CinemaActionButton(
                    text = "稍后提醒",
                    primary = false,
                    modifier = Modifier
                        .focusRequester(remindLaterFocus)
                        .focusProperties {
                            up = remindLaterFocus
                            down = remindLaterFocus
                            left = updateNowFocus
                            right = ignoreFocus
                        },
                    onClick = onRemindLater,
                )
                CinemaActionButton(
                    text = "忽略此版本",
                    primary = false,
                    modifier = Modifier
                        .focusRequester(ignoreFocus)
                        .focusProperties {
                            up = ignoreFocus
                            down = ignoreFocus
                            left = remindLaterFocus
                            right = ignoreFocus
                        },
                    onClick = onIgnoreVersion,
                )
            }
        }
    }
}

private fun formatUpdateOverlayBytes(bytes: Long): String {
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    val tenths = (mb * 10.0).toLong()
    return "${tenths / 10}.${tenths % 10} MB"
}
