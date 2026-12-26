package io.github.luissuarez.frama.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import io.github.luissuarez.frama.domain.BackendCapabilities
import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.domain.PlaybackFailureSampleInput
import io.github.luissuarez.frama.domain.PlaybackSelectionMemoryInput
import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.ExternalPlayerControlEvent
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.PlaybackSessionController
import io.github.luissuarez.frama.player.PlayerEngine
import io.github.luissuarez.frama.player.SubtitleAppearance
import io.github.luissuarez.frama.player.TransportState
import io.github.luissuarez.frama.player.VideoViewportSlot
import io.github.luissuarez.frama.player.resolveBufferProfileDurations
import io.github.luissuarez.frama.player.shouldAutoPlayOnHotReload
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Full-screen Android TV player coordinator.
 *
 * Performance architecture (v0.2.0):
 * - Root collects ONLY low-frequency `engine.state` (transport, speed, buffer preset, errors).
 * - High-frequency 500ms `engine.progress` is isolated inside `PlayerUnifiedBottomBar` and
 *   `PlayerSkipPromptOverlay` so unobstructed playback causes ZERO root recompositions.
 * - Sub-panels live in `PlayerOverlays.kt` and `PlayerFloatingPanel.kt` so ART JIT stays well
 *   below its per-method instruction cap on 32-bit Android TV hardware.
 */
@Composable
fun PlayerScreen(
    itemId: String,
    initialMediaSourceId: String?,
    initialStartPositionMs: Long,
    initialEpisodeContext: EpisodePlaybackContext = EpisodePlaybackContext(),
    initialCardMeta: PlaybackCardMeta = PlaybackCardMeta(),
    autoPlayNextEpisode: Boolean = true,
    autoSkipIntro: Boolean = false,
    capabilities: BackendCapabilities = BackendCapabilities(),
    deviceCapabilities: DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(),
    onBufferPresetSelected: (BufferPreset) -> Unit = {},
    onSubtitleAppearanceChanged: (SubtitleAppearance) -> Unit = {},
    onAssLibassEnabledChanged: (Boolean) -> Unit = {},
    repository: EmbyRepository,
    engine: PlayerEngine,
    sessionController: PlaybackSessionController,
    videoViewport: VideoViewportSlot,
    backPressEvents: SharedFlow<Unit>,
    hostLifecycleEvents: SharedFlow<HostLifecycleEvent>,
    onExit: (PlaybackExitSnapshot?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val uiState by engine.state.collectAsState()

    var activeItemId by remember(itemId) { mutableStateOf(itemId) }
    var activeItemStartPositionMs by remember(itemId) { mutableStateOf(initialStartPositionMs.coerceAtLeast(0L)) }
    var currentSourceId by remember(itemId) { mutableStateOf(initialMediaSourceId) }
    var activePlan by remember(itemId) { mutableStateOf<PlaybackPlan?>(null) }
    var activeCardMeta by remember(itemId) { mutableStateOf(initialCardMeta) }
    var episodeContext by remember(itemId) { mutableStateOf(initialEpisodeContext) }
    var autoNextState by remember(itemId) { mutableStateOf(AutoNextState()) }
    var autoNextTriggeredForSession by remember(itemId) { mutableStateOf<String?>(null) }
    var introDismissedForSession by remember(itemId) { mutableStateOf<String?>(null) }
    var outroDismissedForSession by remember(itemId) { mutableStateOf<String?>(null) }
    var autoSkippedIntroForSession by remember(itemId) { mutableStateOf<String?>(null) }
    var autoRecoveredForItem by remember(itemId) { mutableStateOf<String?>(null) }
    var playerBannerMessage by remember { mutableStateOf<String?>(null) }
    var savingCustomSkip by remember(itemId) { mutableStateOf(false) }
    var downloadingRemoteSubId by remember(itemId) { mutableStateOf<String?>(null) }
    var resolveLoading by remember(itemId) { mutableStateOf(true) }
    var resolveError by remember(itemId) { mutableStateOf<String?>(null) }

    var osdVisible by remember { mutableStateOf(true) }
    var osdInteractionNonce by remember { mutableStateOf(0) }
    var menuState by remember { mutableStateOf(PlayerMenuState()) }
    var activeSkipPrompt by remember(itemId) { mutableStateOf<SkipPrompt?>(null) }
    var showSkipPrompt by remember(itemId) { mutableStateOf(false) }

    var exitPromptArmed by remember { mutableStateOf(false) }
    var previewSeekPositionMs by remember { mutableStateOf<Long?>(null) }
    var pendingSeekTargetMs by remember { mutableStateOf<Long?>(null) }
    var pendingSeekJob by remember(itemId) { mutableStateOf<Job?>(null) }
    var seekHoldSteps by remember { mutableStateOf(0) }
    var pausedByHostStopPositionMs by remember { mutableStateOf<Long?>(null) }
    var isHostStopped by remember { mutableStateOf(false) }
    var loadGeneration by remember(itemId) { mutableStateOf(0L) }
    var activeLoadJob by remember(itemId) { mutableStateOf<Job?>(null) }
    var lastMediaToggleMark by remember { mutableStateOf<TimeMark?>(null) }
    var mediaPlayPauseKeyHeld by remember { mutableStateOf(false) }

    val playerFocusRequester = remember { FocusRequester() }
    val seekBarFocusRequester = remember { FocusRequester() }
    val errorRetryFocusRequester = remember { FocusRequester() }
    val autoNextPlayFocusRequester = remember { FocusRequester() }
    val skipPromptFocusRequester = remember { FocusRequester() }
    val sidePanelFocusRequester = remember { FocusRequester() }
    val menuTabFocusRequesters = remember {
        PlayerDrawerTab.entries.associateWith { FocusRequester() }
    }

    val visibleDrawerTabs = remember(episodeContext.seasonEpisodes) {
        resolvePrimaryPlayerBottomTabs(hasEpisodes = episodeContext.seasonEpisodes.isNotEmpty())
    }
    var openedFromMorePanel by remember(itemId) { mutableStateOf(false) }

    val combinedError = resolveError ?: uiState.errorMessage
    val focusOwner = menuState.focusOwner(
        hasError = combinedError != null,
        autoNextVisible = autoNextState.visible,
        skipPromptVisible = showSkipPrompt,
    )

    val showUnifiedBottomBar = (osdVisible || menuState.menuBarVisible) &&
        !menuState.panelOpen &&
        !autoNextState.visible &&
        combinedError == null &&
        activePlan != null

    LaunchedEffect(showUnifiedBottomBar, menuState.panelOpen) {
        val lift = if (showUnifiedBottomBar && !menuState.panelOpen) 0.16f else 0f
        engine.setSubtitleOverlayLift(lift)
    }

    fun touchOsd() {
        osdVisible = true
        osdInteractionNonce += 1
    }

    fun effectiveDurationMs(): Long =
        engine.progress.value.durationMs.takeIf { it > 0L }
            ?: uiState.durationMs.takeIf { it > 0L }
            ?: activePlan?.durationMs
            ?: 0L

    fun cancelPendingSeek(clearPreview: Boolean = true) {
        pendingSeekJob?.cancel()
        pendingSeekJob = null
        pendingSeekTargetMs = null
        if (clearPreview) {
            previewSeekPositionMs = null
            seekHoldSteps = 0
        }
    }

    fun executeSeekNow(targetMs: Long) {
        cancelPendingSeek(clearPreview = true)
        engine.seekTo(targetMs)
        sessionController.reportSeeked(
            targetPositionMs = targetMs,
            isPaused = uiState.transport != TransportState.PLAYING,
        )
        touchOsd()
    }

    fun commitOrDebounceSeek(targetMs: Long) {
        val progress = engine.progress.value
        val curPos = engine.currentPositionMs()
        val desiredBackMs = resolveBufferProfileDurations(uiState.bufferPreset).backBufferMs.toLong()
        val backWindowMs = if (deviceCapabilities.totalRamMb <= 3_300L) {
            minOf(desiredBackMs, 10_000L)
        } else {
            desiredBackMs
        }
        if (
            shouldCommitSeekImmediately(
                targetMs = targetMs,
                currentPositionMs = curPos,
                bufferedPositionMs = progress.bufferedPositionMs,
                backBufferWindowMs = backWindowMs,
            )
        ) {
            executeSeekNow(targetMs)
            return
        }
        // Out-of-buffer target: keep preview bubble visible and coalesce rapid D-pad taps for 260ms
        // so consecutive taps emit only ONE network range request instead of cascading reconnects.
        pendingSeekJob?.cancel()
        pendingSeekTargetMs = targetMs
        previewSeekPositionMs = targetMs
        val capturedGen = loadGeneration
        pendingSeekJob = scope.launch {
            delay(OUT_OF_BUFFER_SEEK_DEBOUNCE_MS)
            if (activePlan != null && !isHostStopped && loadGeneration == capturedGen && pendingSeekTargetMs == targetMs) {
                executeSeekNow(targetMs)
            } else if (pendingSeekTargetMs == targetMs) {
                cancelPendingSeek(clearPreview = true)
            }
        }
        touchOsd()
    }

    fun togglePlayPause() {
        cancelPendingSeek(clearPreview = true)
        if (uiState.transport == TransportState.PLAYING) {
            engine.pause()
            sessionController.reportPaused(isPaused = true)
        } else {
            engine.play()
            sessionController.reportPaused(isPaused = false)
        }
        touchOsd()
    }

    fun stepSeekBy(deltaMs: Long) {
        val base = previewSeekPositionMs ?: pendingSeekTargetMs ?: engine.currentPositionMs()
        val maxPos = effectiveDurationMs().takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = (base + deltaMs).coerceIn(0L, maxPos)
        commitOrDebounceSeek(target)
    }

    fun handleHorizontalSeekKeyEvent(keyEvent: KeyEvent): Boolean {
        if (activePlan == null) return false
        val dir = if (keyEvent.key == Key.DirectionRight) 1L else -1L
        if (keyEvent.type == KeyEventType.KeyDown) {
            pendingSeekJob?.cancel()
            pendingSeekJob = null
            seekHoldSteps += 1
            val stepMs = when {
                seekHoldSteps >= 12 -> 60_000L
                seekHoldSteps >= 5 -> 30_000L
                else -> 10_000L
            }
            val base = previewSeekPositionMs ?: pendingSeekTargetMs ?: engine.currentPositionMs()
            val maxPos = effectiveDurationMs().takeIf { it > 0L } ?: Long.MAX_VALUE
            val nextTarget = (base + dir * stepMs).coerceIn(0L, maxPos)
            pendingSeekTargetMs = null
            previewSeekPositionMs = nextTarget
            touchOsd()
        } else if (keyEvent.type == KeyEventType.KeyUp) {
            val target = previewSeekPositionMs
            seekHoldSteps = 0
            if (target != null) {
                commitOrDebounceSeek(target)
            }
        }
        return true
    }

    fun exitPlayerNow() {
        cancelPendingSeek(clearPreview = true)
        autoNextState = autoNextState.dismiss()
        engine.setSubtitleOverlayLift(0f)
        val capturedPos = sessionController.finishSession(releaseEngine = true)
        val plan = activePlan
        val effectiveDur = effectiveDurationMs().takeIf { it > 0L }
        val meta = activeCardMeta
        val isEpisode = plan?.seriesId != null ||
            episodeContext.seriesId != null ||
            meta.itemType.equals("Episode", ignoreCase = true)
        val snapshot = plan?.let {
            PlaybackExitSnapshot(
                itemId = it.itemId,
                positionMs = capturedPos,
                durationMs = effectiveDur,
                title = meta.title?.takeIf { t -> t.isNotBlank() } ?: it.title,
                subtitle = meta.subtitle,
                itemType = meta.itemType ?: if (isEpisode) "Episode" else "Movie",
                year = meta.year,
                rating = meta.rating,
                posterUrl = meta.posterUrl,
                backdropUrl = meta.backdropUrl,
                seriesId = it.seriesId ?: episodeContext.seriesId ?: meta.seriesId,
            )
        }
        onExit(snapshot)
    }

    fun closeCurrentPanel() {
        if (openedFromMorePanel && menuState.selectedTab.isSecondaryMoreTab()) {
            openedFromMorePanel = false
            menuState = menuState.openPanel(PlayerDrawerTab.MORE)
            touchOsd()
        } else {
            openedFromMorePanel = false
            val returnTab = if (menuState.selectedTab in visibleDrawerTabs) {
                menuState.selectedTab
            } else {
                PlayerDrawerTab.MORE
            }
            menuState = menuState.closePanel().selectTab(returnTab)
            touchOsd()
        }
    }

    fun handleBackAction() {
        cancelPendingSeek(clearPreview = true)
        when {
            autoNextState.visible -> {
                autoNextState = autoNextState.dismiss()
                touchOsd()
            }
            menuState.panelOpen -> {
                closeCurrentPanel()
            }
            menuState.menuBarVisible -> {
                menuState = menuState.closeAll()
                osdVisible = false
            }
            activeSkipPrompt != null -> {
                val sid = activePlan?.playSessionId
                when (activeSkipPrompt) {
                    is SkipPrompt.SkipIntro -> introDismissedForSession = sid
                    SkipPrompt.SkipOutroToNext -> outroDismissedForSession = sid
                    null -> Unit
                }
                touchOsd()
            }
            combinedError != null -> exitPlayerNow()
            exitPromptArmed -> exitPlayerNow()
            else -> {
                exitPromptArmed = true
                touchOsd()
            }
        }
    }

    suspend fun loadPlayback(
        targetItemId: String,
        targetSourceId: String?,
        startPositionMs: Long,
        autoPlay: Boolean = true,
    ) {
        val reqGen = loadGeneration + 1L
        loadGeneration = reqGen
        autoNextState = autoNextState.dismiss()
        resolveLoading = true
        resolveError = null
        activeItemId = targetItemId
        activeItemStartPositionMs = startPositionMs.coerceAtLeast(0L)
        runCatching {
            sessionController.resolvePlaybackManaged(targetItemId, targetSourceId)
        }.onSuccess { plan ->
            if (!shouldStartResolvedPlayback(reqGen, loadGeneration, isHostStopped)) {
                sessionController.revokeDiscardedPlan(plan)
                resolveLoading = false
                return
            }
            activePlan = plan
            currentSourceId = plan.mediaSourceId
            val effectiveStart = if (startPositionMs >= 0L) startPositionMs else plan.resumePositionMs
            activeItemStartPositionMs = effectiveStart.coerceAtLeast(0L)
            sessionController.startSession(plan, effectiveStart, autoPlay = autoPlay)
            touchOsd()
            scope.launch {
                val ctx = runCatching { repository.getEpisodePlaybackContext(targetItemId) }
                    .getOrNull()
                if (activeItemId == targetItemId && reqGen == loadGeneration) {
                    episodeContext = mergeEpisodePlaybackContext(
                        existing = episodeContext,
                        fetched = ctx,
                        activeItemId = targetItemId,
                    )
                }
            }
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            if (reqGen == loadGeneration) {
                resolveError = err.message ?: "无法解析播放地址"
            }
        }
        if (reqGen == loadGeneration) {
            resolveLoading = false
        }
    }

    fun launchPlaybackLoad(
        targetItemId: String,
        targetSourceId: String?,
        startPositionMs: Long,
        autoPlay: Boolean = true,
    ) {
        cancelPendingSeek(clearPreview = true)
        activeLoadJob?.cancel()
        activeLoadJob = scope.launch {
            loadPlayback(targetItemId, targetSourceId, startPositionMs, autoPlay = autoPlay)
        }
    }

    fun switchToEpisode(target: EpisodeItem, startPositionMs: Long) {
        autoNextState = autoNextState.dismiss()
        menuState = menuState.closeAll()
        activeCardMeta = activeCardMeta.copy(
            title = target.title,
            itemType = "Episode",
            posterUrl = target.posterUrl ?: activeCardMeta.posterUrl,
            backdropUrl = target.posterUrl ?: activeCardMeta.backdropUrl,
            seriesId = activePlan?.seriesId ?: episodeContext.seriesId ?: activeCardMeta.seriesId,
        )
        val idxInCurrent = episodeContext.seasonEpisodes.indexOfFirst { it.id == target.id }
        if (idxInCurrent >= 0) {
            episodeContext = episodeContext.copy(
                nextEpisode = episodeContext.seasonEpisodes.getOrNull(idxInCurrent + 1),
            )
        }
        sessionController.finishSession(releaseEngine = false)
        launchPlaybackLoad(
            targetItemId = target.id,
            targetSourceId = null,
            startPositionMs = startPositionMs,
        )
    }

    LaunchedEffect(itemId) {
        launchPlaybackLoad(itemId, initialMediaSourceId, initialStartPositionMs)
    }

    LaunchedEffect(autoNextState.visible) {
        if (autoNextState.visible && menuState.drawerVisible) {
            menuState = menuState.closeAll()
        }
    }

    LaunchedEffect(focusOwner, menuState.selectedTab, activePlan != null, visibleDrawerTabs) {
        val requester: FocusRequester? = when (focusOwner) {
            PlayerFocusOwner.SIDE_PANEL -> sidePanelFocusRequester
            PlayerFocusOwner.SEEK_BAR -> if (activePlan != null) seekBarFocusRequester else null
            PlayerFocusOwner.MENU_BAR -> {
                if (activePlan != null) {
                    val targetTab = if (menuState.selectedTab in visibleDrawerTabs) {
                        menuState.selectedTab
                    } else {
                        visibleDrawerTabs.first()
                    }
                    if (targetTab != menuState.selectedTab) {
                        menuState = menuState.selectTab(targetTab)
                    }
                    menuTabFocusRequesters.getValue(targetTab)
                } else {
                    null
                }
            }
            PlayerFocusOwner.AUTO_NEXT_OVERLAY -> autoNextPlayFocusRequester
            PlayerFocusOwner.SKIP_PROMPT_OVERLAY -> skipPromptFocusRequester
            PlayerFocusOwner.ERROR_DIALOG -> errorRetryFocusRequester
            PlayerFocusOwner.PLAYER_SURFACE -> playerFocusRequester
        }
        if (requester != null) {
            repeat(5) { attempt ->
                withFrameNanos { }
                if (runCatching { requester.requestFocus() }.isSuccess) {
                    return@LaunchedEffect
                }
                delay(if (attempt == 0) 20L else 45L)
            }
        }
    }

    LaunchedEffect(
        osdVisible,
        osdInteractionNonce,
        menuState.menuBarVisible,
        menuState.panelOpen,
        autoNextState.visible,
        uiState.transport,
        previewSeekPositionMs,
    ) {
        val hideDelayMs = resolvePlayerOverlayAutoHideDelayMs(
            osdVisible = osdVisible,
            menuState = menuState,
            autoNextVisible = autoNextState.visible,
            isSeekingPreview = previewSeekPositionMs != null,
            transport = uiState.transport,
        ) ?: return@LaunchedEffect
        delay(hideDelayMs)
        osdVisible = false
        if (menuState.menuBarVisible && !menuState.panelOpen) {
            menuState = menuState.closeAll()
        }
    }

    LaunchedEffect(playerBannerMessage) {
        if (playerBannerMessage != null) {
            delay(2_800L)
            playerBannerMessage = null
        }
    }

    LaunchedEffect(uiState.lastFailureReport?.reportId) {
        val report = uiState.lastFailureReport ?: return@LaunchedEffect
        sessionController.recordPlaybackFailureManaged(
            reportId = report.reportId,
            input = PlaybackFailureSampleInput(
                category = report.category,
                errorCode = report.errorCode,
                videoCodec = report.videoCodec,
                audioCodec = report.audioCodec,
                container = report.container,
                hdrFormat = report.hdrFormat,
                deviceAbi = deviceCapabilities.primaryAbi,
                memoryTier = deviceCapabilities.memoryTier.storageKey,
                androidSdk = deviceCapabilities.androidSdk,
                usedLocalRelay = report.usedLocalRelay,
                assLibassEnabled = report.assLibassEnabled,
                autoFrameRateEnabled = report.autoFrameRateEnabled,
            ),
        )
    }

    LaunchedEffect(uiState.transport, uiState.recoverableStreamError, activeItemId) {
        val plan = activePlan ?: return@LaunchedEffect
        if (uiState.transport == TransportState.ERROR &&
            uiState.recoverableStreamError &&
            autoRecoveredForItem != activeItemId
        ) {
            autoRecoveredForItem = activeItemId
            val resumePos = resolveRecoveryPositionMs(engine.currentPositionMs(), activeItemStartPositionMs)
            playerBannerMessage = "直连流波动或链接已过期，正在自动重连…"
            delay(600L)
            launchPlaybackLoad(activeItemId, plan.mediaSourceId, resumePos)
        }
    }

    LaunchedEffect(exitPromptArmed) {
        if (exitPromptArmed) {
            delay(2_500L)
            exitPromptArmed = false
        }
    }

    LaunchedEffect(activePlan?.playSessionId, uiState.transport, episodeContext.nextEpisode?.id, autoPlayNextEpisode) {
        val plan = activePlan ?: return@LaunchedEffect
        if (uiState.transport == TransportState.PLAYING) {
            while (true) {
                delay(15_000L)
                sessionController.reportPeriodicProgress(isPaused = false)
            }
        } else if (uiState.transport == TransportState.ENDED) {
            sessionController.finishSession(releaseEngine = false)
            osdVisible = true
            val nextEp = episodeContext.nextEpisode
            if (autoPlayNextEpisode && nextEp != null && autoNextTriggeredForSession != plan.playSessionId) {
                autoNextTriggeredForSession = plan.playSessionId
                autoNextState = AutoNextState().start(nextEp, countdownSeconds = 5)
            }
        }
    }

    LaunchedEffect(autoNextState.visible, autoNextState.nextEpisode?.id) {
        if (!autoNextState.visible) return@LaunchedEffect
        val target = autoNextState.nextEpisode ?: return@LaunchedEffect
        while (autoNextState.visible && autoNextState.secondsRemaining > 0) {
            delay(1_000L)
            if (!autoNextState.visible) return@LaunchedEffect
            autoNextState = autoNextState.tick()
        }
        if (autoNextState.visible && autoNextState.nextEpisode?.id == target.id) {
            switchToEpisode(target = target, startPositionMs = 0L)
        }
    }

    LaunchedEffect(backPressEvents) {
        backPressEvents.collect { handleBackAction() }
    }

    LaunchedEffect(engine) {
        engine.externalControlEvents.collect { ev ->
            if (activePlan == null || sessionController.isSessionTerminated()) return@collect
            when (ev) {
                is ExternalPlayerControlEvent.PlayPauseChanged -> {
                    sessionController.reportPaused(isPaused = ev.isPaused)
                    touchOsd()
                }
                is ExternalPlayerControlEvent.Seeked -> {
                    sessionController.reportSeeked(
                        targetPositionMs = ev.positionMs,
                        isPaused = ev.isPaused,
                    )
                    touchOsd()
                }
            }
        }
    }

    LaunchedEffect(hostLifecycleEvents) {
        hostLifecycleEvents.collect { ev ->
            when (ev) {
                HostLifecycleEvent.STOPPED -> {
                    isHostStopped = true
                    mediaPlayPauseKeyHeld = false
                    cancelPendingSeek(clearPreview = true)
                    // Immediately cancel & invalidate any in-flight resolvePlayback without blocking collect (P2-01).
                    loadGeneration += 1L
                    activeLoadJob?.cancel()
                    activeLoadJob = null
                    val plan = activePlan
                    if (plan == null) {
                        if (resolveLoading) {
                            pausedByHostStopPositionMs = activeItemStartPositionMs
                        }
                    } else if (uiState.transport != TransportState.ENDED) {
                        val resumedPos = if (!sessionController.isSessionTerminated()) {
                            sessionController.finishSession(releaseEngine = true)
                        } else {
                            sessionController.capturedPositionForPlan(plan)
                        }
                        if (resumedPos != null) {
                            pausedByHostStopPositionMs = resumedPos
                        }
                    }
                }
                HostLifecycleEvent.STARTED -> {
                    isHostStopped = false
                    val resumeAt = pausedByHostStopPositionMs
                    if (resumeAt != null) {
                        pausedByHostStopPositionMs = null
                        // Launch on independent cancellable job so subsequent STOPPED is never blocked (P2-01).
                        launchPlaybackLoad(activeItemId, currentSourceId, resumeAt)
                    }
                }
            }
        }
    }

    DisposableEffect(itemId) {
        onDispose {
            cancelPendingSeek(clearPreview = true)
            activeLoadJob?.cancel()
            activeLoadJob = null
            mediaPlayPauseKeyHeld = false
            engine.setSubtitleOverlayLift(0f)
            sessionController.finishSession(releaseEngine = true)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { keyEvent ->
                // Dedicated TV remote media keys work consistently across overlay states.
                // Consume both KeyDown and KeyUp so MediaSession never double-toggles on KeyUp,
                // and debounce toggle keys against held-key repeats.
                if (activePlan != null && combinedError == null) {
                    when (keyEvent.key) {
                        Key.MediaPlayPause -> {
                            when (keyEvent.type) {
                                KeyEventType.KeyDown -> {
                                    val elapsedMs = lastMediaToggleMark?.elapsedNow()?.inWholeMilliseconds
                                    val transition = evaluateMediaToggleKeyDown(mediaPlayPauseKeyHeld, elapsedMs)
                                    mediaPlayPauseKeyHeld = transition.nextIsKeyHeld
                                    if (transition.shouldToggle) {
                                        lastMediaToggleMark = TimeSource.Monotonic.markNow()
                                        togglePlayPause()
                                    }
                                }
                                KeyEventType.KeyUp -> {
                                    mediaPlayPauseKeyHeld = false
                                }
                                else -> Unit
                            }
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaPlay -> {
                            if (keyEvent.type == KeyEventType.KeyDown && uiState.transport != TransportState.PLAYING) {
                                engine.play()
                                sessionController.reportPaused(isPaused = false)
                                touchOsd()
                            }
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaPause -> {
                            if (keyEvent.type == KeyEventType.KeyDown && uiState.transport != TransportState.PAUSED) {
                                engine.pause()
                                sessionController.reportPaused(isPaused = true)
                                touchOsd()
                            }
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaFastForward -> {
                            if (keyEvent.type == KeyEventType.KeyDown) {
                                stepSeekBy(10_000L)
                            }
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaRewind -> {
                            if (keyEvent.type == KeyEventType.KeyDown) {
                                stepSeekBy(-10_000L)
                            }
                            return@onPreviewKeyEvent true
                        }
                    }
                }

                if (menuState.panelOpen) {
                    if (keyEvent.type == KeyEventType.KeyDown &&
                        (keyEvent.key == Key.Back || keyEvent.key == Key.Escape || keyEvent.key == Key.Menu)
                    ) {
                        closeCurrentPanel()
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }

                if (menuState.menuBarVisible) {
                    if (keyEvent.type == KeyEventType.KeyDown) {
                        if (keyEvent.key == Key.Back || keyEvent.key == Key.Escape || keyEvent.key == Key.Menu) {
                            menuState = menuState.closeAll()
                            osdVisible = false
                            return@onPreviewKeyEvent true
                        }
                        touchOsd()
                    }
                    return@onPreviewKeyEvent false
                }

                if (autoNextState.visible) {
                    if (keyEvent.type == KeyEventType.KeyDown &&
                        (keyEvent.key == Key.Back || keyEvent.key == Key.Escape)
                    ) {
                        autoNextState = autoNextState.dismiss()
                        touchOsd()
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }

                if (focusOwner == PlayerFocusOwner.SKIP_PROMPT_OVERLAY) {
                    if (keyEvent.type == KeyEventType.KeyDown &&
                        (keyEvent.key == Key.Back || keyEvent.key == Key.Escape)
                    ) {
                        handleBackAction()
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }

                if (combinedError != null) return@onPreviewKeyEvent false

                when (keyEvent.key) {
                    Key.Back, Key.Escape -> {
                        if (keyEvent.type == KeyEventType.KeyDown) handleBackAction()
                        true
                    }

                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                        if (keyEvent.type == KeyEventType.KeyDown && activePlan != null) {
                            togglePlayPause()
                        }
                        true
                    }

                    Key.DirectionLeft, Key.DirectionRight -> handleHorizontalSeekKeyEvent(keyEvent)

                    Key.DirectionUp -> {
                        if (keyEvent.type == KeyEventType.KeyDown && activePlan != null) {
                            cancelPendingSeek(clearPreview = true)
                            menuState = menuState.openSeekBar()
                            touchOsd()
                        }
                        true
                    }

                    Key.DirectionDown, Key.Menu -> {
                        if (keyEvent.type == KeyEventType.KeyDown && activePlan != null) {
                            cancelPendingSeek(clearPreview = true)
                            menuState = menuState.openBar()
                            touchOsd()
                        }
                        true
                    }

                    else -> false
                }
            },
    ) {
        // Layer 1: Native SurfaceView + SubtitleView host (strictly supplied by androidMain).
        videoViewport(engine, Modifier.fillMaxSize())

        if (focusOwner == PlayerFocusOwner.PLAYER_SURFACE) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(playerFocusRequester)
                    .focusable(),
            )
        }

        // Layer 2: Buffering / Pause center indicator (subscribes to progressFlow ONLY while buffering).
        PlayerCenterIndicator(
            resolveLoading = resolveLoading,
            transport = uiState.transport,
            progressFlow = engine.progress,
            drawerVisible = menuState.drawerVisible,
            autoNextVisible = autoNextState.visible,
            hasError = combinedError != null,
        )

        // Layer 3: Recoverable playback error dialog.
        if (combinedError != null) {
            PlayerErrorOverlay(
                errorMessage = combinedError,
                canSwitchSource = capabilities.supportsMultiVersionSources && (activePlan?.mediaSources?.size ?: 0) > 1,
                retryFocusRequester = errorRetryFocusRequester,
                onRetry = {
                    launchPlaybackLoad(
                        activeItemId,
                        currentSourceId,
                        resolveRecoveryPositionMs(engine.currentPositionMs(), activeItemStartPositionMs),
                    )
                },
                onSwitchSource = {
                    openedFromMorePanel = false
                    menuState = menuState.openPanel(PlayerDrawerTab.SOURCE)
                },
                onExit = { exitPlayerNow() },
            )
        }

        val topHeaderVisible = (osdVisible || menuState.menuBarVisible) &&
            !menuState.panelOpen &&
            combinedError == null

        // Layer 4: Transient top pill banner (drops below top header when header is expanded).
        val bannerText = when {
            exitPromptArmed -> "再按一次返回键退出播放"
            playerBannerMessage != null -> playerBannerMessage
            else -> null
        }
        if (bannerText != null) {
            PlayerTopBanner(text = bannerText, topHeaderVisible = topHeaderVisible)
        }

        // Layer 4a: Intro / Outro skip overlay (isolated progress observer).
        PlayerSkipPromptOverlay(
            progressFlow = engine.progress,
            activePlan = activePlan,
            transport = uiState.transport,
            autoSkipIntro = autoSkipIntro,
            introDismissedForSession = introDismissedForSession,
            outroDismissedForSession = outroDismissedForSession,
            autoSkippedIntroForSession = autoSkippedIntroForSession,
            hasNextEpisode = episodeContext.nextEpisode != null,
            drawerVisible = menuState.drawerVisible,
            autoNextVisible = autoNextState.visible,
            hasError = combinedError != null,
            showUnifiedBottomBar = showUnifiedBottomBar,
            skipPromptFocusRequester = skipPromptFocusRequester,
            onPromptStateChanged = { prompt, visible ->
                if (activeSkipPrompt != prompt) activeSkipPrompt = prompt
                if (showSkipPrompt != visible) showSkipPrompt = visible
            },
            onAutoSkipIntro = { targetMs, sid ->
                autoSkippedIntroForSession = sid
                introDismissedForSession = sid
                executeSeekNow(targetMs)
                playerBannerMessage = "已自动跳过片头"
            },
            onManualSkipIntro = { targetMs, sid ->
                introDismissedForSession = sid
                executeSeekNow(targetMs)
                playerBannerMessage = "已跳过片头"
            },
            onSkipOutroToNext = { sid ->
                outroDismissedForSession = sid
                episodeContext.nextEpisode?.let { nextEp ->
                    switchToEpisode(target = nextEp, startPositionMs = 0L)
                }
            },
        )

        // Layer 4b: Auto-play next episode countdown.
        val nextEp = autoNextState.nextEpisode
        if (autoNextState.visible && nextEp != null && combinedError == null) {
            PlayerAutoNextOverlay(
                nextEpisode = nextEp,
                secondsRemaining = autoNextState.secondsRemaining,
                playFocusRequester = autoNextPlayFocusRequester,
                onPlayNow = { switchToEpisode(target = nextEp, startPositionMs = 0L) },
                onDismiss = {
                    autoNextState = autoNextState.dismiss()
                    touchOsd()
                },
            )
        }

        // Layer 5: Top minimalist cinema header with live wall-clock & isolated finish time estimate.
        val remainingMsProvider = remember(activePlan?.durationMs, uiState.durationMs) {
            {
                val dur = effectiveDurationMs()
                if (dur > 0L) (dur - engine.currentPositionMs()).coerceAtLeast(0L) else 0L
            }
        }
        if (topHeaderVisible) {
            PlayerTopHeaderOverlay(
                title = activePlan?.title ?: "正在加载…",
                subtitle = activeCardMeta.subtitle,
                videoBadge = activePlan?.videoBadge,
                playbackSpeed = uiState.playbackSpeed,
                remainingMsProvider = remainingMsProvider,
            )
        } else if (menuState.panelOpen && !autoNextState.visible && combinedError == null) {
            PlayerCornerClockPill(
                remainingMsProvider = remainingMsProvider,
                playbackSpeed = uiState.playbackSpeed,
            )
        }

        // Layer 6: Ultra-slim Unified Bottom Bar (isolated progress observer).
        if (showUnifiedBottomBar) {
            PlayerUnifiedBottomBar(
                progressFlow = engine.progress,
                fallbackDurationMs = activePlan?.durationMs ?: 0L,
                previewSeekPositionMs = previewSeekPositionMs,
                transport = uiState.transport,
                playbackSpeed = uiState.playbackSpeed,
                menuState = menuState,
                visibleDrawerTabs = visibleDrawerTabs,
                seekBarFocusRequester = seekBarFocusRequester,
                menuTabFocusRequesters = menuTabFocusRequesters,
                onSeekBarFocused = {
                    touchOsd()
                },
                onMoveUpToSeekBar = {
                    menuState = menuState.focusSeekBar()
                    runCatching { seekBarFocusRequester.requestFocus() }
                    touchOsd()
                },
                onMoveDownToMenu = {
                    cancelPendingSeek(clearPreview = true)
                    val targetTab = if (menuState.selectedTab in visibleDrawerTabs) {
                        menuState.selectedTab
                    } else {
                        visibleDrawerTabs.first()
                    }
                    menuState = menuState.focusMenuBar(targetTab)
                    runCatching { menuTabFocusRequesters.getValue(targetTab).requestFocus() }
                    touchOsd()
                },
                onSeekKeyEvent = { ev -> handleHorizontalSeekKeyEvent(ev) },
                onTogglePlayPause = { togglePlayPause() },
                onTabFocused = { tab ->
                    menuState = menuState.selectTab(tab)
                    touchOsd()
                },
                onTabClicked = { tab ->
                    openedFromMorePanel = false
                    menuState = menuState.openPanel(tab)
                },
                onCollapseMenu = {
                    menuState = menuState.closeAll()
                    osdVisible = false
                },
            )
        }

        // Layer 7: Cinema 3.0 Floating Right-Side Glass Card (280x320dp).
        val plan = activePlan
        if (menuState.panelOpen && !autoNextState.visible && plan != null && combinedError == null) {
            PlayerFloatingPanel(
                selectedTab = menuState.selectedTab,
                plan = plan,
                activeItemId = activeItemId,
                uiState = uiState,
                engine = engine,
                episodeContext = episodeContext,
                capabilities = capabilities,
                deviceCapabilities = deviceCapabilities,
                sidePanelFocusRequester = sidePanelFocusRequester,
                onClosePanel = { closeCurrentPanel() },
                onSelectPanelTab = { subTab ->
                    openedFromMorePanel = menuState.selectedTab == PlayerDrawerTab.MORE && subTab.isSecondaryMoreTab()
                    menuState = menuState.openPanel(subTab)
                    touchOsd()
                },
                onBannerMessage = { playerBannerMessage = it },
                onSaveSelection = { input ->
                    scope.launch {
                        runCatching { repository.savePlaybackSelection(input) }
                    }
                },
                onSaveCustomSkip = { nextIntroMs, nextOutroDurMs ->
                    val scopeSeriesId = plan.seriesId ?: episodeContext.seriesId ?: plan.itemId
                    savingCustomSkip = true
                    scope.launch {
                        runCatching {
                            repository.saveSeriesSkipPreference(
                                seriesId = scopeSeriesId,
                                introEndMs = nextIntroMs,
                                outroDurationMs = nextOutroDurMs,
                            )
                        }.onSuccess {
                            val curPlan = activePlan
                            if (curPlan != null && curPlan.itemId == plan.itemId) {
                                val updated = applyCustomSkipToPlan(
                                    plan = curPlan,
                                    customIntroEndMs = nextIntroMs,
                                    customOutroDurationMs = nextOutroDurMs,
                                    fallbackDurationMs = effectiveDurationMs(),
                                )
                                activePlan = updated
                                introDismissedForSession = null
                                outroDismissedForSession = null
                                playerBannerMessage = when {
                                    updated.customIntroEndMs == null && updated.customOutroDurationMs == null ->
                                        "已恢复默认片头片尾"
                                    else ->
                                        "片头 ${formatSkipMarkerDuration(updated.customIntroEndMs)} · 片尾 ${formatSkipMarkerDuration(updated.customOutroDurationMs)}"
                                }
                            }
                        }.onFailure { err ->
                            playerBannerMessage = err.message ?: "保存片头片尾失败"
                        }
                        savingCustomSkip = false
                    }
                },
                onSearchRemoteSubtitles = { lang ->
                    repository.searchRemoteSubtitles(activeItemId, lang)
                },
                onDownloadRemoteSubtitle = { cand ->
                    if (downloadingRemoteSubId == null) {
                        val targetItemId = activeItemId
                        val targetSourceId = plan.mediaSourceId
                        val expectedClientSessionId = plan.clientSessionId
                        val capturedGen = loadGeneration
                        downloadingRemoteSubId = cand.id
                        scope.launch {
                            runCatching {
                                repository.downloadRemoteSubtitle(targetItemId, cand.id)
                            }.onSuccess {
                                if (downloadingRemoteSubId == cand.id) {
                                    downloadingRemoteSubId = null
                                }
                                if (
                                    shouldHotReloadAfterSubtitleDownload(
                                        targetItemId = targetItemId,
                                        activeItemId = activeItemId,
                                        targetSourceId = targetSourceId,
                                        currentSourceId = currentSourceId,
                                        expectedClientSessionId = expectedClientSessionId,
                                        activeClientSessionId = activePlan?.clientSessionId,
                                        capturedGeneration = capturedGen,
                                        currentGeneration = loadGeneration,
                                        isHostStopped = isHostStopped,
                                    )
                                ) {
                                    val liveResumePos = engine.currentPositionMs()
                                    val shouldAutoPlay = shouldAutoPlayOnHotReload(
                                        playWhenReady = uiState.playWhenReady,
                                        transport = uiState.transport,
                                    )
                                    menuState = menuState.closeAll()
                                    playerBannerMessage = "已下载外挂字幕，正在无缝重载…"
                                    launchPlaybackLoad(
                                        targetItemId = targetItemId,
                                        targetSourceId = targetSourceId,
                                        startPositionMs = liveResumePos,
                                        autoPlay = shouldAutoPlay,
                                    )
                                }
                            }.onFailure { err ->
                                if (downloadingRemoteSubId == cand.id) {
                                    downloadingRemoteSubId = null
                                }
                                if (activeItemId == targetItemId) {
                                    playerBannerMessage = err.message ?: "下载在线字幕失败"
                                }
                            }
                        }
                    }
                },
                onSwitchEpisode = { ep, startMs -> switchToEpisode(ep, startMs) },
                onSwitchMediaSource = { src ->
                    val pos = engine.currentPositionMs()
                    val resolvedSeriesId = plan.seriesId ?: episodeContext.seriesId
                    menuState = menuState.closeAll()
                    scope.launch {
                        runCatching {
                            repository.savePlaybackSelection(
                                PlaybackSelectionMemoryInput(
                                    itemId = activeItemId,
                                    seriesId = resolvedSeriesId,
                                    updateMediaSource = true,
                                    mediaSourceId = src.id,
                                    mediaSourceName = src.name,
                                    mediaSourceBadge = src.videoBadge,
                                ),
                            )
                        }
                        launchPlaybackLoad(activeItemId, src.id, pos)
                    }
                },
                onBufferPresetSelected = onBufferPresetSelected,
                onSubtitleAppearanceChanged = onSubtitleAppearanceChanged,
                onAssLibassEnabledChanged = onAssLibassEnabledChanged,
                savingCustomSkip = savingCustomSkip,
                downloadingRemoteSubId = downloadingRemoteSubId,
            )
        }
    }
}
