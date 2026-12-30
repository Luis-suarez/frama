package io.github.luissuarez.frama.mobile.ui

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import io.github.luissuarez.frama.domain.SleepTimerPreset
import io.github.luissuarez.frama.domain.VideoAspectMode
import io.github.luissuarez.frama.domain.computeSkipCueState
import io.github.luissuarez.frama.platform.formatByteSize
import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.Media3PlayerEngine
import io.github.luissuarez.frama.player.Media3VideoViewport
import io.github.luissuarez.frama.player.SubtitleStylePreset
import io.github.luissuarez.frama.player.TransportState
import io.github.luissuarez.frama.player.formatNetworkSpeed
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

private enum class TrackSideTab(val label: String) {
    AUDIO("音轨"),
    SUBTITLE("字幕"),
    SYNC("样式"),
}

private enum class PlayerDragAxis {
    NONE,
    HORIZONTAL_SEEK,
    VERTICAL_BRIGHTNESS,
    VERTICAL_VOLUME,
}

@Composable
fun MobilePlayerScreen(
    uiState: MobileUiState,
    stateHolder: MobileAppStateHolder,
    isTablet: Boolean,
    isLandscape: Boolean,
    onRequestToggleFullscreen: (Boolean) -> Unit,
    onRequestEnterPip: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val density = LocalDensity.current
    val gestureScope = rememberCoroutineScope()

    val playerState by stateHolder.playerEngine.state.collectAsState()
    val tracks by stateHolder.playerEngine.tracks.collectAsState()
    val allOffline by stateHolder.offlineManager.records.collectAsState()

    val isFullCinemaStage = isLandscape || isTablet || uiState.isInPipMode
    val activeSideSheet = uiState.activeSheet?.takeIf {
        it in setOf(
            MobileSheet.PLAYER_EPISODES,
            MobileSheet.PLAYER_TRACKS,
            MobileSheet.PLAYER_SPEED_SLEEP,
            MobileSheet.PLAYER_DIAGNOSTICS,
            MobileSheet.PLAYER_OFFLINE,
        )
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var lastInteractionNonce by remember { mutableIntStateOf(0) }
    var unlockHintVisible by remember { mutableStateOf(false) }
    var holdFast2x by remember { mutableStateOf(false) }
    var holdTargetSpeed by remember { mutableFloatStateOf(2.0f) }
    var speedBeforeHold by remember { mutableFloatStateOf(1.0f) }
    var suppressTapUntilUptimeMs by remember { mutableLongStateOf(0L) }

    // Transient HUD (brightness / volume / double-tap seek / horizontal swipe seek)
    var hudLabel by remember { mutableStateOf<String?>(null) }
    var hudFraction by remember { mutableFloatStateOf(0.5f) }
    var hudIcon by remember { mutableStateOf(MobileIcon.SUN) }
    var gestureSeekPreviewMs by remember { mutableStateOf<Long?>(null) }
    var gestureSeekDeltaMs by remember { mutableLongStateOf(0L) }
    var activeGestureDragging by remember { mutableStateOf(false) }
    var doubleTapSide by remember { mutableStateOf<Int?>(null) } // -1 left, +1 right
    var doubleTapAccumSec by remember { mutableIntStateOf(0) }
    val doubleTapClearJobHolder = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    var stageSize by remember { mutableStateOf(IntSize.Zero) }

    // Auto-skip intro one-shot guard per playback plan
    var autoSkippedPlanId by remember { mutableStateOf<String?>(null) }

    val subtitlePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            stateHolder.importLocalSubtitleForActivePlayback(uri)
        }
    }

    // Playback ENDED auto-advance / sleep-timer is observed directly on MobileAppStateHolder.init
    // (appScope) so background audio-only listening continues cleanly even when the screen is locked.

    // Keep player controls & lock-screen unlock button persistently reachable when TalkBack
    // touch exploration is enabled — listen dynamically so toggling TalkBack mid-playback
    // immediately updates controls auto-hide and lock-screen unlock reachability.
    val localFontScale = androidx.compose.ui.platform.LocalConfiguration.current.fontScale
    var touchExplorationEnabled by remember(context) {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        mutableStateOf(am?.isTouchExplorationEnabled == true)
    }
    DisposableEffect(context) {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
            touchExplorationEnabled = enabled
        }
        am?.addTouchExplorationStateChangeListener(listener)
        touchExplorationEnabled = am?.isTouchExplorationEnabled == true
        onDispose {
            am?.removeTouchExplorationStateChangeListener(listener)
        }
    }
    LaunchedEffect(localFontScale) {
        stateHolder.playerEngine.applySubtitleAppearance(stateHolder.playerEngine.state.value.subtitleAppearance)
    }

    // Automatically reveal player controls when playback reaches natural ENDED so users never stare
    // at a silent, control-less end frame thinking the player froze.
    LaunchedEffect(playerState.transport, uiState.screenLocked, uiState.isInPipMode) {
        if (playerState.transport == TransportState.ENDED && !uiState.screenLocked && !uiState.isInPipMode) {
            controlsVisible = true
        }
    }

    // Auto-hide controls after 4.5s while playing (exempt under TalkBack touch exploration)
    LaunchedEffect(controlsVisible, lastInteractionNonce, playerState.transport, activeSideSheet, touchExplorationEnabled) {
        if (!touchExplorationEnabled &&
            controlsVisible &&
            activeSideSheet == null &&
            playerState.transport == TransportState.PLAYING
        ) {
            delay(4_500L)
            controlsVisible = false
        }
    }

    // Auto-hide unlock hint after 3s (exempt under TalkBack so unlock button stays focusable)
    LaunchedEffect(unlockHintVisible, uiState.screenLocked, touchExplorationEnabled) {
        if (!touchExplorationEnabled && unlockHintVisible && uiState.screenLocked) {
            delay(3_000L)
            unlockHintVisible = false
        }
    }

    // Clean up pending double-tap ripple timer on dispose
    DisposableEffect(Unit) {
        onDispose {
            doubleTapClearJobHolder[0]?.cancel()
            doubleTapClearJobHolder[0] = null
        }
    }

    // Dynamic subtitle avoidance when 300dp right glass card is open in landscape/tablet
    val avoidancePx = remember(activeSideSheet, isFullCinemaStage, density) {
        if (activeSideSheet != null && isFullCinemaStage) {
            with(density) { (MobileTokens.LandscapeSideCardWidth + MobileTokens.LandscapeSideCardMargin * 2).roundToPx() }
        } else {
            0
        }
    }
    LaunchedEffect(avoidancePx) {
        stateHolder.playerEngine.setSubtitleHorizontalAvoidancePx(avoidancePx)
    }
    DisposableEffect(Unit) {
        onDispose {
            stateHolder.playerEngine.setSubtitleHorizontalAvoidancePx(0)
        }
    }

    // Restore window brightness override when leaving player so system auto-brightness resumes cleanly
    DisposableEffect(activity) {
        onDispose {
            activity?.window?.let { win ->
                val lp = win.attributes
                if (lp.screenBrightness >= 0f) {
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    win.attributes = lp
                }
            }
        }
    }

    // Dynamic subtitle vertical lift & mobile ASS pivot when controls are visible:
    // - Idle (controls hidden): 0.0f so native libass top signs & bottom bilingual captions render 1:1 with zero top clipping.
    // - Tablet 16:10 full-screen controls: 0.16f around 0.44H (controls now sit cleanly in the 40dp letterbox/screen edge so video stays maximally clear).
    // - Phone landscape controls: 0.36f around 0.40H so bottom bilingual ASS captions clear the SeekBar thumb by >= 22dp with zero collision.
    // - Phone portrait 16:9 single-row controls: 0.24f lift around 0.14H (`scale = 0.724`) so bilingual bottom ASS clears the SeekBar cleanly.
    LaunchedEffect(controlsVisible, activeSideSheet, isFullCinemaStage, isTablet) {
        val (lift, pivotY) = when {
            controlsVisible && activeSideSheet == null && isFullCinemaStage && isTablet -> 0.16f to 0.44f
            controlsVisible && activeSideSheet == null && isFullCinemaStage -> 0.36f to 0.40f
            controlsVisible && activeSideSheet == null && !isFullCinemaStage -> 0.24f to 0.14f
            else -> 0.0f to 0.44f
        }
        (stateHolder.playerEngine as? Media3PlayerEngine)?.setMobileAssPivotRatioY(pivotY)
        stateHolder.playerEngine.setSubtitleOverlayLift(lift)
    }

    val plan = uiState.activePlan
    val errText = formatFriendlyPlaybackError(
        rawUiError = uiState.playerError,
        engineErrorMessage = playerState.errorMessage,
        failureCategory = playerState.lastFailureReport?.category,
    )
    val isolationProfileId = stateHolder.activeIsolationProfileId()
    val activePlanServerId = plan?.serverId ?: uiState.activeServer?.id.orEmpty()
    val currentDockOfflineRec = remember(allOffline, isolationProfileId, activePlanServerId, plan?.itemId, plan?.seriesId) {
        if (plan == null || activePlanServerId.isBlank()) {
            null
        } else {
            val itemKey = io.github.luissuarez.frama.domain.offlineIsolationKey(
                profileId = isolationProfileId,
                serverId = activePlanServerId,
                itemId = plan.seriesId ?: plan.itemId,
                episodeId = if (!plan.seriesId.isNullOrBlank()) plan.itemId else null,
            )
            allOffline[itemKey]
        }
    }
    // Read duration from low-frequency PlayerUiState / plan so root MobilePlayerScreen NEVER
    // subscribes to the 500ms high-frequency progress tick during idle full-screen playback.
    val effectiveDurationMs = playerState.durationMs.takeIf { it > 0L } ?: plan?.durationMs ?: 0L
    val latestDurationMs by rememberUpdatedState(effectiveDurationMs)
    val latestPlayWhenReady by rememberUpdatedState(playerState.playWhenReady)
    val latestPlaybackSpeed by rememberUpdatedState(playerState.playbackSpeed)

    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val videoAspectRatio = remember(playerState.videoResolution, uiState.aspectMode) {
        if (uiState.aspectMode == VideoAspectMode.RATIO_16_9) {
            16f / 9f
        } else {
            val parts = playerState.videoResolution?.split("×", "x", "X")
            val w = parts?.getOrNull(0)?.trim()?.toFloatOrNull()
            val h = parts?.getOrNull(1)?.trim()?.toFloatOrNull()
            if (w != null && h != null && w > 0f && h > 0f) w / h else (16f / 9f)
        }
    }
    val verticalLetterboxDp = remember(stageSize, videoAspectRatio, uiState.aspectMode, isFullCinemaStage, density) {
        if (!isFullCinemaStage || uiState.aspectMode == VideoAspectMode.FILL || stageSize.width <= 0 || stageSize.height <= 0) {
            0.dp
        } else {
            val videoH = stageSize.width.toFloat() / videoAspectRatio
            val barPx = ((stageSize.height.toFloat() - videoH) / 2f).coerceAtLeast(0f)
            with(density) { barPx.toDp() }
        }
    }
    // Anchor full-screen HUD strictly to physical screen safe insets (displayCutout / statusBars /
    // navigationBars) — NEVER boxed into 16:9 letterbox/pillarbox columns — so:
    // 1) 16:10 tablets naturally place chrome in the 40dp top/bottom edges maximizing clear video;
    // 2) 20:9 landscape phones unlock ~180dp of extra horizontal breathing room (spacious even at 1.3x);
    // 3) Switching aspect ratio (Fit / Fill / 4:3) NEVER shifts button positions under the user's thumb.
    val stageFontScale = LocalDensity.current.fontScale
    val topChromeInset = if (isFullCinemaStage) {
        statusTop + if (stageFontScale >= 1.2f) 12.dp else 8.dp
    } else {
        4.dp
    }
    val bottomChromeInset = if (isFullCinemaStage) navBottom + 8.dp else 4.dp
    val layoutDirection = LocalLayoutDirection.current
    val cutoutInsets = WindowInsets.displayCutout.asPaddingValues()
    val symmetricCutout = maxOf(
        cutoutInsets.calculateStartPadding(layoutDirection),
        cutoutInsets.calculateEndPadding(layoutDirection),
    )
    val horizontalChromeStart = if (isFullCinemaStage) {
        val baseMargin = if (isTablet) 24.dp else 20.dp
        maxOf(baseMargin, symmetricCutout + 12.dp)
    } else {
        10.dp
    }
    val horizontalChromeEnd = horizontalChromeStart
    val systemGestureInsets = WindowInsets.systemGestures.asPaddingValues()
    // In portrait embedded 16:9 stage (~219dp tall), the video box sits BELOW the status bar
    // and far ABOVE the bottom navigation gesture bar — reserving full-screen top/bottom system
    // insets would carve >35% dead zone out of the video area. Keep a compact 12dp edge guard.
    val topEdgeGuardPx = with(density) {
        if (isFullCinemaStage) {
            maxOf(systemGestureInsets.calculateTopPadding(), statusTop, 28.dp).toPx()
        } else {
            12.dp.toPx()
        }
    }
    val leftEdgeGuardPx = with(density) {
        maxOf(systemGestureInsets.calculateStartPadding(layoutDirection), 28.dp).toPx()
    }
    val rightEdgeGuardPx = with(density) {
        maxOf(systemGestureInsets.calculateEndPadding(layoutDirection), 28.dp).toPx()
    }
    val bottomEdgeGuardPx = with(density) {
        if (isFullCinemaStage) {
            maxOf(systemGestureInsets.calculateBottomPadding(), 24.dp).toPx()
        } else {
            12.dp.toPx()
        }
    }

    fun bumpControls() {
        lastInteractionNonce += 1
        controlsVisible = true
    }

    fun seekByDelta(deltaMs: Long) {
        val dur = latestDurationMs.coerceAtLeast(1L)
        val target = (stateHolder.playerEngine.currentPositionMs() + deltaMs).coerceIn(0L, dur)
        stateHolder.seekActivePlayback(target)
        val side = if (deltaMs < 0) -1 else 1
        val stepSec = kotlin.math.abs(deltaMs / 1_000L).toInt().coerceAtLeast(1)
        doubleTapAccumSec = if (doubleTapSide == side) doubleTapAccumSec + stepSec else stepSec
        doubleTapSide = side
        doubleTapClearJobHolder[0]?.cancel()
        doubleTapClearJobHolder[0] = gestureScope.launch {
            delay(650L)
            doubleTapSide = null
            doubleTapAccumSec = 0
        }
    }

    fun applyAbsoluteBrightness(targetFraction: Float) {
        val window = activity?.window ?: return
        val lp = window.attributes
        val next = targetFraction.coerceIn(0.05f, 1.0f)
        lp.screenBrightness = next
        window.attributes = lp
        hudIcon = MobileIcon.SUN
        hudFraction = next
        hudLabel = "亮度 ${(next * 100).roundToInt()}%"
    }

    fun applyAbsoluteVolume(targetIndex: Int, maxVol: Int) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val clamped = targetIndex.coerceIn(0, maxVol)
        if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != clamped) {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0)
        }
        hudIcon = MobileIcon.AUDIO
        hudFraction = clamped.toFloat() / maxVol.toFloat()
        hudLabel = "音量 ${(hudFraction * 100).roundToInt()}%"
    }

    // Core Video + Gesture + Overlay stage (reused for both Portrait top 16:9 and Landscape/Tablet full screen)
    val videoStageComposable: @Composable (Modifier) -> Unit = { stageModifier ->
        val keepScreenOn = !uiState.audioOnlyMode &&
            (playerState.transport == TransportState.PLAYING || playerState.transport == TransportState.BUFFERING)
        Box(
            modifier = stageModifier
                .background(Color.Black)
                .onSizeChanged { stageSize = it }
                .testTag("player_video_stage"),
        ) {
            // Background video + gesture + chrome container (hidden from TalkBack while side floating card, 5G guard, or error overlay is open)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (activeSideSheet != null ||
                            (uiState.meteredPlaybackPauseNotice && uiState.playingOfflineRecord == null && !uiState.isInPipMode) ||
                            (errText != null && !uiState.isInPipMode)
                        ) {
                            Modifier.clearAndSetSemantics { hideFromAccessibility() }
                        } else {
                            Modifier
                        },
                    ),
            ) {
            Media3VideoViewport(
                engine = stateHolder.playerEngine,
                keepScreenOn = keepScreenOn,
                modifier = Modifier.fillMaxSize(),
            )

            // Audio-only listening backdrop curtain (kept below gesture layer so tapping empty space
            // still toggles playback controls; interactive restore card is placed ABOVE gesture layer).
            if (uiState.audioOnlyMode && !uiState.isInPipMode && errText == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.radialGradient(
                                listOf(Color(0xEB222234), Color(0xFA07070A)),
                            ),
                        ),
                )
            }

            // Gesture surface: respects real WindowInsets.systemGestures + mutually exclusive
            // horizontal swipe seek / left brightness / right volume / double-tap ±10s / hold 2x-3x.
            // IMPORTANT: Drag detector MUST be placed BEFORE detectTapGestures so consumed drag moves
            // & pointer-up events never fall through to trigger an accidental onTap/onDoubleTap.
            if (!uiState.isInPipMode) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(
                            uiState.screenLocked,
                            activeSideSheet,
                            stageSize,
                            topEdgeGuardPx,
                            leftEdgeGuardPx,
                            rightEdgeGuardPx,
                            bottomEdgeGuardPx,
                        ) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                if (uiState.screenLocked || activeSideSheet != null || stageSize.width <= 0 || stageSize.height <= 0) {
                                    return@awaitEachGesture
                                }
                                val startX = down.position.x
                                val startY = down.position.y
                                // Respect ALL 4 system edge gesture zones (top notification shade,
                                // left/right system back gestures, bottom home/recents bar).
                                if (startY < topEdgeGuardPx ||
                                    startX < leftEdgeGuardPx ||
                                    startX > stageSize.width - rightEdgeGuardPx ||
                                    startY > stageSize.height - bottomEdgeGuardPx
                                ) {
                                    return@awaitEachGesture
                                }

                                val touchSlop = viewConfiguration.touchSlop
                                var axis = PlayerDragAxis.NONE
                                var baseSeekPosMs = stateHolder.playerEngine.currentPositionMs().coerceAtLeast(0L)
                                var pendingSeekMs: Long? = null
                                var dragStartBrightness = 0.5f
                                var dragStartVolumeFrac = 0.5f
                                var dragMaxVolume = 15

                                // Independent hold-2x/3x state machine inside awaitEachGesture:
                                // once engaged after 380ms without dragging, stays locked regardless
                                // of natural thumb drift (> touchSlop) until finger actually lifts!
                                var engagedHoldHere = false
                                val inHoldZone = startX in (stageSize.width * 0.08f)..(stageSize.width * 0.92f)
                                val holdTimerJob = if (inHoldZone) {
                                    gestureScope.launch {
                                        delay(380L)
                                        if (axis == PlayerDragAxis.NONE &&
                                            !activeGestureDragging &&
                                            !holdFast2x &&
                                            !uiState.screenLocked &&
                                            latestPlayWhenReady
                                        ) {
                                            speedBeforeHold = latestPlaybackSpeed
                                            val boostSpeed = if (latestPlaybackSpeed >= 2.0f) 3.0f else 2.0f
                                            holdTargetSpeed = boostSpeed
                                            holdFast2x = true
                                            engagedHoldHere = true
                                            stateHolder.playerEngine.setSpeed(boostSpeed)
                                        }
                                    }
                                } else {
                                    null
                                }

                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) {
                                            if (axis != PlayerDragAxis.NONE || engagedHoldHere) {
                                                change.consume()
                                                suppressTapUntilUptimeMs = SystemClock.uptimeMillis() + 180L
                                            }
                                            if (axis == PlayerDragAxis.HORIZONTAL_SEEK && pendingSeekMs != null) {
                                                val commitMs = pendingSeekMs!!
                                                stateHolder.seekActivePlayback(commitMs)
                                            }
                                            break
                                        }
                                        // Once long-press speed boost engages, consume all move jitter
                                        // smoothly until pointer-up so thumb drift NEVER cancels 2x speed.
                                        if (engagedHoldHere) {
                                            change.consume()
                                            continue
                                        }
                                        val dx = change.position.x - startX
                                        val dy = change.position.y - startY
                                        if (axis == PlayerDragAxis.NONE) {
                                            if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) {
                                                holdTimerJob?.cancel()
                                                activeGestureDragging = true
                                                axis = if (kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.15f) {
                                                    baseSeekPosMs = stateHolder.playerEngine.currentPositionMs().coerceAtLeast(0L)
                                                    PlayerDragAxis.HORIZONTAL_SEEK
                                                } else if (startX < stageSize.width * 0.5f) {
                                                    dragStartBrightness = readCurrentBrightnessFraction(context, activity?.window)
                                                    PlayerDragAxis.VERTICAL_BRIGHTNESS
                                                } else {
                                                    val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                                                    dragMaxVolume = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
                                                    val curVol = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                                                    dragStartVolumeFrac = curVol.toFloat() / dragMaxVolume.toFloat()
                                                    PlayerDragAxis.VERTICAL_VOLUME
                                                }
                                            }
                                        }

                                        when (axis) {
                                            PlayerDragAxis.HORIZONTAL_SEEK -> {
                                                change.consume()
                                                val durMs = latestDurationMs
                                                if (durMs > 0L) {
                                                    val spanMs = (durMs / 2L).coerceIn(45_000L, 180_000L)
                                                    val deltaMs = ((dx / stageSize.width.toFloat()) * spanMs).toLong()
                                                    val targetMs = (baseSeekPosMs + deltaMs).coerceIn(0L, durMs)
                                                    pendingSeekMs = targetMs
                                                    gestureSeekPreviewMs = targetMs
                                                    gestureSeekDeltaMs = targetMs - baseSeekPosMs
                                                }
                                            }

                                            PlayerDragAxis.VERTICAL_BRIGHTNESS -> {
                                                change.consume()
                                                val totalUpDy = startY - change.position.y
                                                val effectiveGestureH = maxOf(
                                                    stageSize.height.toFloat(),
                                                    with(density) { 280.dp.toPx() },
                                                )
                                                val nextBrightness = computeGestureBrightnessFraction(
                                                    startFraction = dragStartBrightness,
                                                    deltaUpPx = totalUpDy,
                                                    stageHeightPx = effectiveGestureH,
                                                )
                                                applyAbsoluteBrightness(nextBrightness)
                                            }

                                            PlayerDragAxis.VERTICAL_VOLUME -> {
                                                change.consume()
                                                val totalUpDy = startY - change.position.y
                                                val effectiveGestureH = maxOf(
                                                    stageSize.height.toFloat(),
                                                    with(density) { 280.dp.toPx() },
                                                )
                                                val nextVolIdx = computeGestureVolumeIndex(
                                                    startFraction = dragStartVolumeFrac,
                                                    deltaUpPx = totalUpDy,
                                                    stageHeightPx = effectiveGestureH,
                                                    maxVolume = dragMaxVolume,
                                                )
                                                applyAbsoluteVolume(nextVolIdx, dragMaxVolume)
                                            }

                                            PlayerDragAxis.NONE -> Unit
                                        }
                                    }
                                } finally {
                                    holdTimerJob?.cancel()
                                    if (engagedHoldHere) {
                                        holdFast2x = false
                                        suppressTapUntilUptimeMs = SystemClock.uptimeMillis() + 200L
                                        stateHolder.playerEngine.setSpeed(speedBeforeHold)
                                    }
                                    if (axis != PlayerDragAxis.NONE) {
                                        suppressTapUntilUptimeMs = SystemClock.uptimeMillis() + 160L
                                    }
                                    activeGestureDragging = false
                                    hudLabel = null
                                    gestureSeekPreviewMs = null
                                    gestureSeekDeltaMs = 0L
                                }
                            }
                        }
                        .pointerInput(uiState.screenLocked, activeSideSheet, stageSize) {
                            detectTapGestures(
                                onTap = { offset ->
                                    if (SystemClock.uptimeMillis() < suppressTapUntilUptimeMs) return@detectTapGestures
                                    if (uiState.screenLocked) {
                                        unlockHintVisible = true
                                    } else if (activeSideSheet != null) {
                                        stateHolder.closeSheet()
                                    } else {
                                        // Chain consecutive 3rd/4th taps on the same side while double-tap seek
                                        // ripple is still active (+20s / +30s) instead of accidentally toggling HUD.
                                        val w = stageSize.width.toFloat().coerceAtLeast(1f)
                                        val activeSide = doubleTapSide
                                        if (activeSide == -1 && offset.x < w * 0.35f) {
                                            seekByDelta(-10_000L)
                                        } else if (activeSide == 1 && offset.x > w * 0.65f) {
                                            seekByDelta(10_000L)
                                        } else {
                                            controlsVisible = !controlsVisible
                                            if (controlsVisible) lastInteractionNonce += 1
                                        }
                                    }
                                },
                                onDoubleTap = { offset ->
                                    if (SystemClock.uptimeMillis() < suppressTapUntilUptimeMs) return@detectTapGestures
                                    if (uiState.screenLocked || activeSideSheet != null) return@detectTapGestures
                                    val w = stageSize.width.toFloat().coerceAtLeast(1f)
                                    when {
                                        offset.x < w * 0.35f -> seekByDelta(-10_000L)
                                        offset.x > w * 0.65f -> seekByDelta(10_000L)
                                        else -> {
                                            stateHolder.toggleOrResumeActivePlayback()
                                            bumpControls()
                                        }
                                    }
                                },
                                onLongPress = {
                                    // Handled by drift-tolerant awaitEachGesture above; non-null
                                    // onLongPress prevents TapGestureDetector from falling back to onTap.
                                },
                            )
                        },
                )
            }

            // Audio-only interactive restore card placed ABOVE gesture surface so tapping
            // "恢复画面" is NEVER intercepted by full-screen tap/drag detectors, while tapping
            // empty space around the card still toggles top/bottom controls normally.
            // Strictly hidden while `screenLocked == true` so pocket/bedside lock cannot be
            // bypassed and the center card never collides with the left-side unlock pill.
            if (uiState.audioOnlyMode && !uiState.screenLocked && !uiState.isInPipMode && errText == null && activeSideSheet == null) {
                val compactAudioCard = !isFullCinemaStage
                Row(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = if (compactAudioCard) 14.dp else 20.dp)
                        .clip(RoundedCornerShape(if (compactAudioCard) 16.dp else 18.dp))
                        .background(Color(0xDC111118))
                        .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(if (compactAudioCard) 16.dp else 18.dp))
                        .padding(horizontal = if (compactAudioCard) 12.dp else 14.dp, vertical = if (compactAudioCard) 10.dp else 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (compactAudioCard) 10.dp else 12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(if (compactAudioCard) 36.dp else 44.dp)
                            .clip(CircleShape)
                            .background(Color(0x26F5C542)),
                        contentAlignment = Alignment.Center,
                    ) {
                        MobileVectorIcon(MobileIcon.HEADPHONES, MobileTokens.AccentGold, size = if (compactAudioCard) 18.dp else 22.dp)
                    }
                    Column(modifier = Modifier.weight(1f, fill = false)) {
                        Text(
                            text = if (compactAudioCard) "仅音频听剧 · 省电中" else "后台仅音频听剧 · 已暂停画面渲染省电",
                            fontSize = if (compactAudioCard) 11.5.sp else 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MobileTokens.AccentGold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = plan?.title ?: "正在播放",
                            fontSize = if (compactAudioCard) 13.sp else 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = MobileTokens.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    MobilePrimaryCtaButton(
                        text = "恢复画面",
                        onClick = stateHolder::toggleAudioOnlyMode,
                        modifier = Modifier.testTag("btn_audio_only_restore_video"),
                    )
                }
            }

            // Horizontal swipe seek preview HUD (`目标时间 / 总时长 · ±XXs`)
            gestureSeekPreviewMs?.let { targetMs ->
                val deltaSec = gestureSeekDeltaMs / 1_000L
                val deltaTag = if (deltaSec >= 0L) "+${deltaSec}s" else "${deltaSec}s"
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xEB0F0F16))
                        .border(1.dp, Color(0x88F5C542), RoundedCornerShape(14.dp))
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "${formatMobileTimeMs(targetMs)} / ${formatMobileTimeMs(effectiveDurationMs)}",
                        fontSize = 15.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    Text(
                        text = deltaTag,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MobileTokens.AccentGold,
                    )
                }
            }

            // Release hold-2x when user taps pill or lifts finger — clears top chrome, cutout, and top ASS signs
            if (holdFast2x && !uiState.screenLocked) {
                val holdPillTopPad = if (controlsVisible) {
                    topChromeInset + 52.dp
                } else {
                    maxOf(topChromeInset + 10.dp, 46.dp)
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = holdPillTopPad)
                        .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xEB101016))
                        .border(1.dp, Color(0xA6F5C542), RoundedCornerShape(999.dp))
                        .clickable(role = Role.Button) {
                            holdFast2x = false
                            stateHolder.playerEngine.setSpeed(speedBeforeHold)
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MobileVectorIcon(MobileIcon.SKIP_FORWARD, MobileTokens.AccentGold, size = 14.dp)
                    Text(
                        text = "${String.format(Locale.US, "%.1fx", holdTargetSpeed)} 倍速播放中",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MobileTokens.AccentGold,
                    )
                }
            }

            // Brightness / Volume HUD:
            // - Full-screen landscape/tablet: anchored below the top bar (`topChromeInset + 56dp`).
            // - Portrait 16:9 compact stage (~220dp tall): centered cleanly so it NEVER collides
            //   with top buttons or top ASS signage.
            hudLabel?.let { text ->
                Row(
                    modifier = Modifier
                        .align(if (isFullCinemaStage) Alignment.TopCenter else Alignment.Center)
                        .then(
                            if (isFullCinemaStage) {
                                Modifier.padding(top = topChromeInset + 56.dp)
                            } else {
                                Modifier
                            },
                        )
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xE60F0F16))
                        .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(999.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MobileVectorIcon(hudIcon, MobileTokens.AccentGold, size = 16.dp)
                    Text(text, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary)
                    Box(
                        modifier = Modifier
                            .width(72.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(99.dp))
                            .background(Color(0x38FFFFFF)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(hudFraction.coerceIn(0f, 1f))
                                .background(MobileTokens.AccentGold),
                        )
                    }
                }
            }

            // Double-tap ±10s ripple (strictly hidden whenever a side floating card is open;
            // anchored inside horizontalPillarboxDp with 100% opaque obsidian fill to prevent seam splits).
            if (activeSideSheet == null) {
                doubleTapSide?.let { side ->
                    Column(
                        modifier = Modifier
                            .align(if (side < 0) Alignment.CenterStart else Alignment.CenterEnd)
                            .padding(
                                start = if (side < 0) horizontalChromeStart + 22.dp else 0.dp,
                                end = if (side > 0) horizontalChromeEnd + 22.dp else 0.dp,
                            )
                            .size(88.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF14141C))
                            .border(1.dp, Color(0xFF383846), CircleShape)
                            .testTag("player_double_tap_ripple"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        MobileVectorIcon(
                            if (side < 0) MobileIcon.REWIND_10 else MobileIcon.FORWARD_10,
                            MobileTokens.AccentGold,
                            size = 22.dp,
                        )
                        val shownSec = doubleTapAccumSec.coerceAtLeast(10)
                        Text(
                            text = if (side < 0) "-${shownSec}s" else "+${shownSec}s",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = MobileTokens.TextPrimary,
                        )
                    }
                }
            }

            // Screen lock floating unlock capsule (persistent under TalkBack; 3s tap hint otherwise)
            if (uiState.screenLocked && (unlockHintVisible || touchExplorationEnabled) && !uiState.isInPipMode) {
                Row(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .displayCutoutPadding()
                        .padding(start = 20.dp)
                        .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xEB111118))
                        .border(1.dp, MobileTokens.AccentGold, RoundedCornerShape(999.dp))
                        .clickable(role = Role.Button) {
                            stateHolder.toggleScreenLock()
                            bumpControls()
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    MobileVectorIcon(MobileIcon.UNLOCK, MobileTokens.AccentGold, size = 17.dp)
                    Text("点按解锁屏幕", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.AccentGold)
                }
            }

            // Skip Intro / Outro Next Episode cue leaf:
            // - Full cinema stage (landscape / tablet): fixed Alignment.BottomEnd over video.
            // - Portrait phone: auto-skip still fires here, while the tappable pill is hosted in
            //   PortraitPlayerCompanionPanel header (zero jumping, zero subtitle/PiP collision!).
            if (plan != null && (plan.introStartMs != null || plan.outroStartMs != null)) {
                PlayerSkipCueLeaf(
                    plan = plan,
                    effectiveDurationMs = effectiveDurationMs,
                    hasNextEpisode = uiState.episodeContext.nextEpisode != null,
                    autoSkipIntro = uiState.corePrefs.autoSkipIntro,
                    autoSkippedPlanId = autoSkippedPlanId,
                    onMarkAutoSkipped = { autoSkippedPlanId = it },
                    visible = isFullCinemaStage && !uiState.screenLocked && !uiState.isInPipMode && activeSideSheet == null && errText == null,
                    isFullCinemaStage = isFullCinemaStage,
                    controlsVisible = controlsVisible,
                    verticalLetterboxDp = verticalLetterboxDp,
                    horizontalChromeEnd = horizontalChromeEnd,
                    bottomChromeInset = bottomChromeInset,
                    navBottom = navBottom,
                    stateHolder = stateHolder,
                    onPlayNextEpisode = {
                        uiState.episodeContext.nextEpisode?.let { nextEp ->
                            stateHolder.playEpisodePreservingOnlineEdition(nextEp.id)
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
            }

            // 5-second undo capsule after automatic intro skip (full-screen stage only;
            // portrait embedded 16:9 hosts the undo capsule inside the companion header below so
            // it NEVER obscures center video or subtitles on compact 219dp video frames).
            if (isFullCinemaStage && uiState.lastIntroSkipPositionMs != null && !uiState.screenLocked && !uiState.isInPipMode && activeSideSheet == null && errText == null) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(
                            start = horizontalChromeStart,
                            bottom = if (controlsVisible) bottomChromeInset + 102.dp else maxOf(verticalLetterboxDp, navBottom) + 18.dp,
                        )
                        .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                        .testTag("btn_undo_intro_skip")
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xFF14141C))
                        .border(1.dp, Color(0x99F5C542), RoundedCornerShape(999.dp))
                        .clickable(role = Role.Button, onClick = stateHolder::undoIntroSkip)
                        .padding(horizontal = 15.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("已跳过片头", fontSize = 12.5.sp, color = MobileTokens.TextPrimary)
                    Text("撤销", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = MobileTokens.AccentGold)
                }
            }

            // Buffering / Loading overlay leaf (subscribes to network speed ONLY while buffering)
            if ((uiState.playerLoading || playerState.transport == TransportState.BUFFERING) && !uiState.isInPipMode && errText == null) {
                PlayerBufferingBadgeLeaf(
                    stateHolder = stateHolder,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            // Hairline 8dp whisper-light bottom feather in portrait idle state (0.18 alpha) so subtitles stay 100% clear
            if (!isFullCinemaStage && !controlsVisible && !uiState.isInPipMode && errText == null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(8.dp)
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Transparent,
                                1.0f to Color(0x2E070709),
                            ),
                        ),
                )
            }

            // Light-translucent player chrome (CENTER 60%-70%+ COMPLETELY CLEAR, ZERO SCRIM!)
            if (controlsVisible && !uiState.screenLocked && !uiState.isInPipMode && activeSideSheet == null && errText == null) {
                // Full-width top soft exponential gradient spanning 100% physical width (zero vertical boxed cut).
                // On phone landscape: 70dp top + 90dp bottom = 160dp total -> central 0%-scrim region is 61.1% on Pixel 7.
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(
                            when {
                                isTablet -> 96.dp
                                isFullCinemaStage && stageFontScale >= 1.2f -> 76.dp
                                isFullCinemaStage -> 70.dp
                                else -> 48.dp
                            },
                        )
                        .background(
                            Brush.verticalGradient(
                                0.0f to if (isFullCinemaStage) Color(0x88000000) else Color(0x66000000),
                                0.56f to if (isFullCinemaStage) Color(0x36000000) else Color(0x1C000000),
                                1.0f to Color.Transparent,
                            ),
                        ),
                )

                // Top bar cleanly anchored inside physical screen safe edges; in portrait 16:9 omit redundant
                // title text (already displayed immediately below in companion header) so top ASS signs stay 100% clear.
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(
                            start = horizontalChromeStart,
                            end = horizontalChromeEnd,
                            top = topChromeInset,
                            bottom = 4.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        val isPhoneLandscape = !isTablet && isLandscape
                        MobileCircleIconButton(
                            icon = MobileIcon.BACK,
                            contentDescription = if (isPhoneLandscape) "返回竖屏播放" else "退出播放器",
                            onClick = {
                                if (isPhoneLandscape) {
                                    onRequestToggleFullscreen(false)
                                } else {
                                    stateHolder.exitPlayer()
                                }
                            },
                            containerColor = Color(0xFF14141C),
                            borderColor = Color(0xFF383846),
                            size = 48.dp,
                            iconSize = 19.dp,
                            modifier = Modifier.testTag("btn_player_back"),
                        )
                        if (isFullCinemaStage) {
                            Column(modifier = Modifier.weight(1f)) {
                                CinemaDualShadowText(
                                    text = plan?.title ?: "正在加载…",
                                    fontSize = if (isTablet) 16.sp else 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White,
                                    maxLines = 1,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    plan?.videoBadge?.takeIf { it.isNotBlank() }?.let { badge ->
                                        MobileSpecPill(
                                            text = badge,
                                            textColor = MobileTokens.AccentGold,
                                            backgroundColor = Color(0xFF12121A),
                                            borderColor = Color(0x88F5C542),
                                        )
                                    }
                                    val subtitleBadge = if (uiState.playingOfflineRecord != null) {
                                        "本地离线直读"
                                    } else {
                                        uiState.activeServer?.name.orEmpty()
                                    }
                                    if (subtitleBadge.isNotBlank()) {
                                        MobileSpecPill(
                                            text = subtitleBadge,
                                            textColor = Color(0xF5FFFFFF),
                                            backgroundColor = Color(0xB312121A),
                                            borderColor = Color(0x45FFFFFF),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (isFullCinemaStage) {
                            MobileCircleIconButton(
                                icon = MobileIcon.HEADPHONES,
                                contentDescription = "后台仅音频听剧",
                                onClick = stateHolder::toggleAudioOnlyMode,
                                tint = if (uiState.audioOnlyMode) MobileTokens.AccentGold else Color.White,
                                containerColor = Color(0xFF14141C),
                                borderColor = Color(0xFF383846),
                                size = 48.dp,
                                iconSize = 18.dp,
                            )
                        }
                        MobileCircleIconButton(
                            icon = MobileIcon.PIP,
                            contentDescription = "画中画小窗",
                            onClick = onRequestEnterPip,
                            containerColor = Color(0xFF14141C),
                            borderColor = Color(0xFF383846),
                            size = 48.dp,
                            iconSize = 18.dp,
                        )
                        MobileCircleIconButton(
                            icon = MobileIcon.LOCK,
                            contentDescription = "锁定播放屏幕",
                            onClick = {
                                stateHolder.toggleScreenLock()
                                unlockHintVisible = true
                            },
                            containerColor = Color(0xFF14141C),
                            borderColor = Color(0xFF383846),
                            size = 48.dp,
                            iconSize = 18.dp,
                            modifier = Modifier.testTag("btn_player_lock"),
                        )
                    }
                }

                // Full-width bottom soft gradient spanning 100% physical width (zero vertical boxed cut).
                // Portrait 16:9 uses a 76dp bottom feather so white timestamps stay crisp on pure snow frames.
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(if (isTablet) 118.dp else if (isFullCinemaStage) 94.dp else 76.dp)
                        .background(
                            if (isFullCinemaStage) {
                                Brush.verticalGradient(
                                    0.0f to Color.Transparent,
                                    0.42f to Color(0x5C070709),
                                    1.0f to Color(0xC2070709),
                                )
                            } else {
                                Brush.verticalGradient(
                                    0.0f to Color.Transparent,
                                    0.46f to Color(0x6B070709),
                                    1.0f to Color(0xCC070709),
                                )
                            },
                        ),
                )

                // Bottom progress & control dock:
                // - Portrait 16:9: ultra-compact single 48dp row [Play/Pause] + [SeekBar] + [Fullscreen]
                //   so bottom ASS captions float >= 20dp clear above the SeekBar with zero overlap.
                // - Full cinema (phone landscape / tablet): spacious 2-row cinema dock.
                if (!isFullCinemaStage) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .testTag("player_landscape_controls")
                            .padding(
                                start = horizontalChromeStart,
                                end = horizontalChromeEnd,
                                bottom = bottomChromeInset,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        val portraitPlaying = playerState.playWhenReady && playerState.transport != TransportState.ENDED
                        PlayerDockButton(
                            icon = if (portraitPlaying) MobileIcon.PAUSE else MobileIcon.PLAY,
                            label = null,
                            contentDesc = if (portraitPlaying) "暂停" else "播放",
                            onClick = {
                                stateHolder.toggleOrResumeActivePlayback()
                                bumpControls()
                            },
                            testTagName = "btn_player_play_pause",
                        )
                        PlayerSeekBarRowLeaf(
                            stateHolder = stateHolder,
                            fallbackDurationMs = effectiveDurationMs,
                            playWhenReady = playerState.playWhenReady,
                            isTablet = false,
                            onInteraction = { lastInteractionNonce += 1 },
                            modifier = Modifier.weight(1f),
                        )
                        PlayerDockButton(
                            icon = MobileIcon.FULLSCREEN,
                            label = null,
                            contentDesc = "切换横屏全屏播放",
                            onClick = { onRequestToggleFullscreen(true) },
                            testTagName = "btn_player_fullscreen",
                        )
                    }
                } else {
                // Full-width cinema dock aligned strictly to physical screen safe insets (displayCutout + margin),
                // giving generous spacing on 20:9 phones (even at 1.3x font scale) and stable muscle memory across aspect ratios.
                val horizontalDockEdge = horizontalChromeStart
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .testTag("player_landscape_controls")
                        .padding(bottom = bottomChromeInset),
                ) {
                    // Isolated progress leaf so 500ms timeline updates ONLY recompose this seekbar row
                    // and NEVER trigger full-tree recomposition of MobilePlayerScreen.
                    PlayerSeekBarRowLeaf(
                        stateHolder = stateHolder,
                        fallbackDurationMs = effectiveDurationMs,
                        playWhenReady = playerState.playWhenReady,
                        isTablet = isTablet,
                        withGlassTimeCapsules = true,
                        onInteraction = { lastInteractionNonce += 1 },
                        modifier = Modifier.padding(start = horizontalChromeStart, end = horizontalChromeEnd),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = horizontalDockEdge, end = horizontalDockEdge)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0x880B0B14))
                            .border(0.6.dp, Color(0x2BFFFFFF), RoundedCornerShape(14.dp))
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val landscapePlaying = playerState.playWhenReady && playerState.transport != TransportState.ENDED
                            PlayerDockButton(
                                icon = if (landscapePlaying) MobileIcon.PAUSE else MobileIcon.PLAY,
                                label = null,
                                contentDesc = if (landscapePlaying) "暂停" else "播放",
                                onClick = {
                                    stateHolder.toggleOrResumeActivePlayback()
                                    bumpControls()
                                },
                                testTagName = "btn_player_play_pause",
                            )
                            PlayerDockButton(
                                icon = MobileIcon.REWIND_10,
                                label = "10s",
                                contentDesc = "快退 10 秒",
                                onClick = { seekByDelta(-10_000L); bumpControls() },
                            )
                            PlayerDockButton(
                                icon = MobileIcon.FORWARD_10,
                                label = "10s",
                                contentDesc = "快进 10 秒",
                                onClick = { seekByDelta(10_000L); bumpControls() },
                            )
                            if (uiState.episodeContext.nextEpisode != null) {
                                PlayerDockButton(
                                    icon = MobileIcon.NEXT_EPISODE,
                                    label = if (isTablet) "下一集" else null,
                                    contentDesc = "播放下一集",
                                    onClick = {
                                        uiState.episodeContext.nextEpisode?.let {
                                            stateHolder.playEpisodePreservingOnlineEdition(it.id)
                                        }
                                    },
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.End,
                        ) {
                            val dockToolsScroll = rememberScrollState()
                            Box(
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .height(IntrinsicSize.Min)
                                    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                                    .drawWithContent {
                                        drawContent()
                                        if (dockToolsScroll.canScrollForward && dockToolsScroll.maxValue > 8) {
                                            drawRect(
                                                brush = Brush.horizontalGradient(
                                                    0.0f to Color.Black,
                                                    0.91f to Color.Black,
                                                    1.0f to Color.Transparent,
                                                ),
                                                blendMode = BlendMode.DstIn,
                                            )
                                        }
                                    },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .horizontalScroll(dockToolsScroll)
                                        .padding(end = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val hasEpisodes = uiState.episodeContext.seasonEpisodes.isNotEmpty() || !plan?.seriesId.isNullOrBlank()
                                    if (hasEpisodes) {
                                        PlayerDockButton(
                                            icon = MobileIcon.EPISODES,
                                            label = "选集",
                                            contentDesc = "分季选集",
                                            onClick = { stateHolder.openSheet(MobileSheet.PLAYER_EPISODES) },
                                            testTagName = "btn_player_episodes",
                                        )
                                    }
                                    val speedLabel = if (uiState.sleepTimerPreset != SleepTimerPreset.OFF) {
                                        "${String.format(Locale.US, "%.2gx", playerState.playbackSpeed)}·${uiState.sleepTimerPreset.shortLabel}"
                                    } else {
                                        "${String.format(Locale.US, "%.2gx", playerState.playbackSpeed)}"
                                    }
                                    PlayerDockButton(
                                        icon = MobileIcon.SPEED,
                                        label = speedLabel,
                                        contentDesc = "播放倍速与定时关闭",
                                        highlighted = kotlin.math.abs(playerState.playbackSpeed - 1.0f) > 0.01f ||
                                            uiState.sleepTimerPreset != SleepTimerPreset.OFF,
                                        onClick = { stateHolder.openSheet(MobileSheet.PLAYER_SPEED_SLEEP) },
                                        testTagName = "btn_player_speed",
                                    )
                                    PlayerDockButton(
                                        icon = MobileIcon.SUBTITLE,
                                        label = "字幕",
                                        contentDesc = "字幕设置",
                                        onClick = { stateHolder.openSheet(MobileSheet.PLAYER_TRACKS, initialTracksTab = 1) },
                                        testTagName = "btn_player_tracks",
                                    )
                                    PlayerDockButton(
                                        icon = MobileIcon.AUDIO,
                                        label = "音轨",
                                        contentDesc = "音轨与版本选择",
                                        onClick = { stateHolder.openSheet(MobileSheet.PLAYER_TRACKS, initialTracksTab = 0) },
                                    )
                                    val aspectDockLabel = if (isTablet) {
                                        uiState.aspectMode.label
                                    } else {
                                        when (uiState.aspectMode) {
                                            VideoAspectMode.FIT -> "比例"
                                            VideoAspectMode.FILL -> "铺满"
                                            VideoAspectMode.RATIO_16_9 -> "16:9"
                                        }
                                    }
                                    PlayerDockButton(
                                        icon = MobileIcon.ASPECT,
                                        label = aspectDockLabel,
                                        contentDesc = "切换画面比例，当前${uiState.aspectMode.label}",
                                        highlighted = uiState.aspectMode != VideoAspectMode.FIT,
                                        onClick = {
                                            val entries = VideoAspectMode.entries
                                            val next = entries[(entries.indexOf(uiState.aspectMode) + 1) % entries.size]
                                            stateHolder.setAspectMode(next)
                                            stateHolder.showToast("画面比例：${next.label}")
                                            bumpControls()
                                        },
                                        testTagName = "btn_player_aspect",
                                    )
                                    PlayerDockButton(
                                        icon = MobileIcon.INFO,
                                        label = null,
                                        contentDesc = "播放与解码信息",
                                        onClick = { stateHolder.openSheet(MobileSheet.PLAYER_DIAGNOSTICS) },
                                    )
                                    if (plan != null) {
                                        val isOfflinePlaying = uiState.playingOfflineRecord != null
                                        val dockStatus = currentDockOfflineRec?.status
                                        val dockMatchesActiveSource = isOfflinePlaying ||
                                            currentDockOfflineRec == null ||
                                            currentDockOfflineRec.mediaSourceId.isBlank() ||
                                            plan.mediaSourceId.isBlank() ||
                                            currentDockOfflineRec.mediaSourceId == plan.mediaSourceId
                                        val isCachedSameSource = isOfflinePlaying ||
                                            (dockStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED && dockMatchesActiveSource)
                                        val isCachedOtherSource = !isOfflinePlaying &&
                                            dockStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED &&
                                            !dockMatchesActiveSource
                                        val isDownloading = dockStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.DOWNLOADING
                                        val isQueued = dockStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.QUEUED
                                        val isPaused = dockStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.PAUSED
                                        val isFailed = dockStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.FAILED
                                        val offlineDockLabel = when {
                                            isCachedSameSource -> "已缓存"
                                            isCachedOtherSource -> "他版缓存"
                                            isDownloading -> "${(currentDockOfflineRec!!.progressFraction * 100).toInt()}%"
                                            isQueued -> "排队中"
                                            isPaused -> "已暂停"
                                            isFailed -> "重试"
                                            else -> "缓存"
                                        }
                                        val offlineDockColor = when {
                                            isCachedSameSource -> MobileTokens.Success
                                            isFailed -> MobileTokens.Error
                                            else -> MobileTokens.AccentGold
                                        }
                                        PlayerDockButton(
                                            icon = if (isCachedSameSource) MobileIcon.CHECK else MobileIcon.DOWNLOAD,
                                            label = offlineDockLabel,
                                            contentDesc = when {
                                                isOfflinePlaying -> "当前为本地离线播放，点按打开离线缓存浮卡"
                                                isCachedSameSource -> "当前版本已离线缓存，点按打开离线缓存浮卡"
                                                isCachedOtherSource -> "本地已缓存其他片源版本，点按打开离线缓存浮卡"
                                                isDownloading -> "正在离线缓存，点按打开离线缓存浮卡"
                                                isQueued -> "正在排队等待离线缓存，点按打开离线缓存浮卡"
                                                isPaused -> "离线缓存已暂停，点按打开离线缓存浮卡"
                                                isFailed -> "离线缓存失败，点按打开离线缓存浮卡"
                                                else -> "离线缓存当前内容，点按打开离线缓存浮卡"
                                            },
                                            highlighted = isCachedSameSource || isCachedOtherSource || isDownloading || isQueued || isPaused || isFailed,
                                            highlightColor = offlineDockColor,
                                            onClick = {
                                                stateHolder.openSheet(MobileSheet.PLAYER_OFFLINE)
                                                bumpControls()
                                            },
                                            testTagName = "btn_player_offline",
                                        )
                                    }
                                }
                            }
                            // Pin Exit Fullscreen strictly OUTSIDE horizontalScroll so it NEVER clips on
                            // 16:9 / 18:9 phones, 1.3x large fonts, or wide aspect labels!
                            if (!isTablet && isLandscape) {
                                PlayerDockButton(
                                    icon = MobileIcon.EXIT_FULLSCREEN,
                                    label = null,
                                    contentDesc = "退出横屏全屏",
                                    onClick = { onRequestToggleFullscreen(false) },
                                    testTagName = "btn_player_exit_fullscreen",
                                )
                            }
                        }
                    }
                }
                }
            }
            } // end background video + chrome container

            // Landscape / Tablet Right Floating Glass Card (`300dp` width, `10dp` air gap, `18dp` radius, <=0.18 backdrop)
            // Uses a SIBLING scrim layer so clickable scrim never merges card descendants or TalkBack semantics.
            if (activeSideSheet != null && isFullCinemaStage && !uiState.isInPipMode) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MobileTokens.PlayerCardBackdropScrim)
                            .clickable(
                                onClickLabel = "关闭侧边面板",
                                onClick = stateHolder::closeSheet,
                            ),
                    )
                    PlayerSideFloatingCard(
                        sheet = activeSideSheet,
                        uiState = uiState,
                        playerState = playerState,
                        tracks = tracks,
                        stateHolder = stateHolder,
                        isTablet = isTablet,
                        onPickLocalSubtitle = {
                            subtitlePickerLauncher.launch(arrayOf("*/*"))
                        },
                        onClose = stateHolder::closeSheet,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .displayCutoutPadding()
                            .padding(MobileTokens.LandscapeSideCardMargin)
                            .width(MobileTokens.LandscapeSideCardWidth)
                            .heightIn(max = if (isTablet) 520.dp else 372.dp)
                            .testTag("player_right_floating_card"),
                    )
                }
            }
        }
    }

    // Single unified composition tree so portrait <-> landscape rotation NEVER destroys or
    // recreates Media3VideoViewport / SurfaceView / AssSubtitleView (zero flicker, zero dropped cues).
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isFullCinemaStage) Color.Black else MobileTokens.Bg)
            .then(if (!isFullCinemaStage) Modifier.testTag("screen_player_portrait") else Modifier),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (!isFullCinemaStage) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(statusTop)
                        .background(Color.Black),
                )
            }
            videoStageComposable(
                if (isFullCinemaStage) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                },
            )
            if (!isFullCinemaStage) {
                val hideCompanionA11y = uiState.screenLocked ||
                    activeSideSheet != null ||
                    (uiState.meteredPlaybackPauseNotice && uiState.playingOfflineRecord == null && !uiState.isInPipMode) ||
                    (uiState.playerError ?: playerState.errorMessage) != null
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    PortraitPlayerCompanionPanel(
                        uiState = uiState,
                        playerState = playerState,
                        tracks = tracks,
                        stateHolder = stateHolder,
                        onPickLocalSubtitle = { subtitlePickerLauncher.launch(arrayOf("*/*")) },
                        modifier = Modifier
                            .fillMaxSize()
                            .then(
                                if (hideCompanionA11y) {
                                    Modifier.clearAndSetSemantics { hideFromAccessibility() }
                                } else {
                                    Modifier
                                },
                            ),
                    )
                    if (uiState.screenLocked) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color(0xC8070709))
                                .semantics(mergeDescendants = true) {
                                    contentDescription = "屏幕已锁定防误触，请点击上方视频画面中的解锁按钮恢复操作"
                                }
                                .pointerInput(Unit) {
                                    awaitPointerEventScope {
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            ev.changes.forEach { it.consume() }
                                            unlockHintVisible = true
                                        }
                                    }
                                }
                                .padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                MobileVectorIcon(MobileIcon.LOCK, MobileTokens.AccentGold, size = 24.dp)
                                Text(
                                    text = "屏幕已锁定防误触",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MobileTokens.TextPrimary,
                                )
                                Text(
                                    text = "请点击上方视频画面中的解锁按钮恢复操作",
                                    fontSize = 12.sp,
                                    color = MobileTokens.TextMuted,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Real-time Wi-Fi -> metered 5G/hotspot handoff pause guard (NEVER covers offline local playback)
        if (uiState.meteredPlaybackPauseNotice && uiState.playingOfflineRecord == null && errText == null && !uiState.isInPipMode) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { paneTitle = "移动网络省流提醒" }
                    .background(Color(0xEB07070A))
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        }
                    }
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 380.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .clip(RoundedCornerShape(18.dp))
                        .background(MobileTokens.Surface)
                        .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(18.dp))
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MobileVectorIcon(MobileIcon.SHIELD, MobileTokens.AccentGold, size = 20.dp)
                        Text("已切换至移动网络", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MobileTokens.TextPrimary)
                    }
                    Text(
                        text = "当前已开启「${uiState.mobileSettings.cellularQuality.label}」省流保护，已为您暂停在线播放以避免意外消耗移动流量。",
                        fontSize = 13.sp,
                        color = MobileTokens.TextSecondary,
                    )
                    MobilePrimaryCtaButton(
                        text = "按省流画质续播",
                        icon = MobileIcon.PLAY,
                        onClick = stateHolder::resumePlaybackWithCellularCap,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    MobileTonalButton(
                        text = "本次继续原画播放",
                        onClick = stateHolder::resumePlaybackOriginalOnCellular,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MobileTonalButton(
                            text = "返回",
                            onClick = stateHolder::dismissMeteredNoticeAndExitPlayer,
                            modifier = Modifier.weight(1f),
                        )
                        MobileTonalButton(
                            text = "始终原画",
                            onClick = stateHolder::persistOriginalCellularAndResume,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // Full-window scrollable playback error overlay (hosted outside the 231dp portrait 16:9
        // stage so 5G cellular-cap bypass + retry buttons NEVER clip even at 1.3x accessibility scale).
        if (errText != null && !uiState.isInPipMode) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { paneTitle = "播放遇到问题" }
                    .background(Color(0xEB07070A))
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        }
                    }
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 380.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .clip(RoundedCornerShape(18.dp))
                        .background(MobileTokens.Surface)
                        .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(18.dp))
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MobileVectorIcon(MobileIcon.WARNING, MobileTokens.Error, size = 20.dp)
                        Text("播放遇到问题", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MobileTokens.TextPrimary)
                    }
                    Text(errText, fontSize = 13.sp, color = MobileTokens.TextSecondary)
                    if (uiState.playerErrorCanBypassCellularCap) {
                        MobilePrimaryCtaButton(
                            text = "本次原画直出播放",
                            icon = MobileIcon.PLAY,
                            onClick = stateHolder::retryActivePlaybackOriginalQuality,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("btn_player_bypass_cellular"),
                        )
                        MobileTonalButton(
                            text = "移动网络始终原画播放",
                            onClick = stateHolder::persistOriginalCellularQualityAndRetry,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MobileTonalButton(text = "返回", onClick = stateHolder::exitPlayer, modifier = Modifier.weight(1f))
                        val retryOnClick: () -> Unit = {
                            val route = uiState.route as? MobileRoute.Player
                            val activeOfflineRec = uiState.playingOfflineRecord
                            if (activeOfflineRec != null) {
                                stateHolder.playOfflineRecord(activeOfflineRec)
                            } else if (route != null) {
                                val matchingPlan = uiState.activePlan?.takeIf { it.itemId == route.itemId }
                                val targetSourceId = matchingPlan?.mediaSourceId?.takeIf { it.isNotBlank() } ?: route.mediaSourceId
                                val resumePosMs = if (matchingPlan != null) {
                                    stateHolder.playerEngine.currentPositionMs().takeIf { it > 0L }
                                } else {
                                    null
                                }
                                stateHolder.playItem(
                                    itemId = route.itemId,
                                    mediaSourceId = targetSourceId,
                                    preferOfflineCache = false,
                                    overrideResumePositionMs = resumePosMs,
                                )
                            }
                        }
                        if (uiState.playerErrorCanBypassCellularCap) {
                            MobileTonalButton(
                                text = "重试起播",
                                onClick = retryOnClick,
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            MobilePrimaryCtaButton(
                                text = "重试起播",
                                onClick = retryOnClick,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        // Portrait player bottom sheet for tracks / speed / diag (sibling scrim preserves card semantics)
        if (!isFullCinemaStage && activeSideSheet != null) {
            Box(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x99000000))
                        .clickable(
                            onClickLabel = "关闭面板",
                            onClick = stateHolder::closeSheet,
                        ),
                )
                PlayerSideFloatingCard(
                    sheet = activeSideSheet,
                    uiState = uiState,
                    playerState = playerState,
                    tracks = tracks,
                    stateHolder = stateHolder,
                    isTablet = false,
                    onPickLocalSubtitle = { subtitlePickerLauncher.launch(arrayOf("*/*")) },
                    onClose = stateHolder::closeSheet,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .navigationBarsPadding()
                        .padding(10.dp),
                )
            }
        }
    }
}

@Composable
private fun PlayerSkipCueLeaf(
    plan: io.github.luissuarez.frama.player.PlaybackPlan,
    effectiveDurationMs: Long,
    hasNextEpisode: Boolean,
    autoSkipIntro: Boolean,
    autoSkippedPlanId: String?,
    onMarkAutoSkipped: (String) -> Unit,
    visible: Boolean,
    isFullCinemaStage: Boolean,
    controlsVisible: Boolean,
    verticalLetterboxDp: androidx.compose.ui.unit.Dp,
    horizontalChromeEnd: androidx.compose.ui.unit.Dp,
    bottomChromeInset: androidx.compose.ui.unit.Dp,
    navBottom: androidx.compose.ui.unit.Dp,
    stateHolder: MobileAppStateHolder,
    onPlayNextEpisode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val skipCue by remember(
        stateHolder.playerEngine,
        effectiveDurationMs,
        plan.introStartMs,
        plan.introEndMs,
        plan.outroStartMs,
        hasNextEpisode,
    ) {
        stateHolder.playerEngine.progress
            .map { p ->
                val dur = p.durationMs.takeIf { it > 0L } ?: effectiveDurationMs
                computeSkipCueState(
                    positionMs = p.positionMs,
                    durationMs = dur,
                    introStartMs = plan.introStartMs,
                    introEndMs = plan.introEndMs,
                    outroStartMs = plan.outroStartMs,
                    hasNextEpisode = hasNextEpisode,
                )
            }
            .distinctUntilChanged()
    }.collectAsState(initial = null)
    val cue = skipCue

    LaunchedEffect(cue?.kind, plan.playSessionId, autoSkipIntro) {
        if (autoSkipIntro &&
            cue != null &&
            cue.kind == io.github.luissuarez.frama.domain.SkipCueKind.INTRO &&
            autoSkippedPlanId != plan.playSessionId
        ) {
            onMarkAutoSkipped(plan.playSessionId)
            stateHolder.triggerIntroSkip(cue.targetPositionMs, isAutomatic = true)
        }
    }

    if (cue != null && visible) {
        Box(
            modifier = modifier
                .padding(
                    end = horizontalChromeEnd,
                    bottom = if (controlsVisible) bottomChromeInset + 102.dp else maxOf(verticalLetterboxDp, navBottom) + 18.dp,
                )
                .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                .clickable(role = Role.Button) {
                    if (cue.kind == io.github.luissuarez.frama.domain.SkipCueKind.INTRO) {
                        stateHolder.triggerIntroSkip(cue.targetPositionMs, isAutomatic = false)
                    } else {
                        onPlayNextEpisode()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFF12121A))
                    .border(1.dp, Color(0x99F5C542), RoundedCornerShape(999.dp))
                    .padding(
                        horizontal = if (isFullCinemaStage) 16.dp else 12.dp,
                        vertical = if (isFullCinemaStage) 10.dp else 6.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MobileVectorIcon(MobileIcon.SKIP_FORWARD, MobileTokens.AccentGold, size = 14.dp)
                Text(
                    text = cue.label,
                    fontSize = if (isFullCinemaStage) 13.sp else 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MobileTokens.TextPrimary,
                )
            }
        }
    }
}

@Composable
private fun PlayerBufferingBadgeLeaf(
    stateHolder: MobileAppStateHolder,
    modifier: Modifier = Modifier,
) {
    val progress by stateHolder.playerEngine.progress.collectAsState()
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0xCC0D0D14))
            .border(1.dp, MobileTokens.Hairline, RoundedCornerShape(999.dp))
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val speedStr = formatNetworkSpeed(progress.networkSpeedBytesPerSec)
        Text(
            text = if (speedStr != null) "缓冲中 · $speedStr" else "正在加载视频流…",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MobileTokens.TextPrimary,
        )
    }
}

@Composable
private fun PlayerSeekBarRowLeaf(
    stateHolder: MobileAppStateHolder,
    fallbackDurationMs: Long,
    playWhenReady: Boolean,
    isTablet: Boolean,
    withGlassTimeCapsules: Boolean = false,
    onInteraction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progress by stateHolder.playerEngine.progress.collectAsState()
    val dur = progress.durationMs.takeIf { it > 0L } ?: fallbackDurationMs
    var scrubbing by remember { mutableStateOf(false) }
    var scrubPosMs by remember { mutableLongStateOf(0L) }
    val shownPos = if (scrubbing) scrubPosMs else progress.positionMs

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = if (withGlassTimeCapsules) {
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x880B0B14))
                    .border(0.5.dp, Color(0x28FFFFFF), RoundedCornerShape(8.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            } else {
                Modifier
            },
        ) {
            CinemaDualShadowText(
                text = formatMobileTimeMs(shownPos),
                fontSize = if (isTablet) 12.5.sp else 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
        }
        CinemaSeekBar(
            positionMs = shownPos,
            bufferedMs = progress.bufferedPositionMs,
            durationMs = dur,
            onScrubChange = { nextMs ->
                scrubbing = true
                scrubPosMs = nextMs
                onInteraction()
            },
            onScrubFinished = { finalMs ->
                scrubbing = false
                stateHolder.seekActivePlayback(finalMs)
            },
            onScrubCancel = {
                scrubbing = false
            },
            modifier = Modifier
                .weight(1f)
                .testTag("slider_player_seek"),
        )
        Box(
            modifier = if (withGlassTimeCapsules) {
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x880B0B14))
                    .border(0.5.dp, Color(0x28FFFFFF), RoundedCornerShape(8.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            } else {
                Modifier
            },
        ) {
            CinemaDualShadowText(
                text = formatMobileTimeMs(dur),
                fontSize = if (isTablet) 12.5.sp else 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xF5FFFFFF),
            )
        }
    }
}

@Composable
private fun CinemaSeekBar(
    positionMs: Long,
    bufferedMs: Long,
    durationMs: Long,
    onScrubChange: (Long) -> Unit,
    onScrubFinished: (Long) -> Unit,
    onScrubCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val safeDur = durationMs.coerceAtLeast(1L)
    val progressFrac = (positionMs.toFloat() / safeDur.toFloat()).coerceIn(0f, 1f)
    val bufferedFrac = (bufferedMs.toFloat() / safeDur.toFloat()).coerceIn(progressFrac, 1f)
    var barWidthPx by remember { mutableIntStateOf(1) }
    var lastScrubMs by remember { mutableLongStateOf(positionMs) }

    Box(
        modifier = modifier
            .height(MobileTokens.MinTouchTarget)
            .onSizeChanged { barWidthPx = it.width.coerceAtLeast(1) }
            .pointerInput(safeDur, barWidthPx) {
                detectTapGestures { offset ->
                    val frac = (offset.x / barWidthPx.toFloat()).coerceIn(0f, 1f)
                    val target = (frac * safeDur).toLong()
                    lastScrubMs = target
                    onScrubChange(target)
                    onScrubFinished(target)
                }
            }
            .pointerInput(safeDur, barWidthPx) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val frac = (offset.x / barWidthPx.toFloat()).coerceIn(0f, 1f)
                        val target = (frac * safeDur).toLong()
                        lastScrubMs = target
                        onScrubChange(target)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val frac = (change.position.x / barWidthPx.toFloat()).coerceIn(0f, 1f)
                        val target = (frac * safeDur).toLong()
                        lastScrubMs = target
                        onScrubChange(target)
                    },
                    onDragEnd = { onScrubFinished(lastScrubMs) },
                    onDragCancel = { onScrubCancel() },
                )
            }
            .semantics {
                contentDescription = "播放进度条"
                stateDescription = "${(progressFrac * 100).toInt()}%"
                progressBarRangeInfo = ProgressBarRangeInfo(progressFrac, 0f..1f)
                setProgress { targetFrac ->
                    val target = (targetFrac.coerceIn(0f, 1f) * safeDur).toLong()
                    onScrubChange(target)
                    onScrubFinished(target)
                    true
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        // High-luminance-safe obsidian cinema track (dark outline + dark glass base + amber fill)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.5.dp)
                .clip(RoundedCornerShape(99.dp))
                .background(Color(0x66101018))
                .border(0.8.dp, Color(0x99050508), RoundedCornerShape(99.dp)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(bufferedFrac)
                    .background(Color(0x88FFFFFF)),
            )
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(progressFrac)
                    .background(MobileTokens.AccentGold),
            )
        }
        // Crisp 15dp pure-white circular thumb with dark ring aligned on active tip
        val thumbOffsetDp = with(LocalDensity.current) {
            ((barWidthPx * progressFrac) - 7.5.dp.toPx()).coerceIn(0f, (barWidthPx - 15.dp.toPx()).coerceAtLeast(0f)).toDp()
        }
        Box(
            modifier = Modifier
                .padding(start = thumbOffsetDp)
                .size(15.dp)
                .clip(CircleShape)
                .background(Color.White)
                .border(1.5.dp, Color(0x99050508), CircleShape),
        )
    }
}

@Composable
private fun PlayerDockButton(
    icon: MobileIcon,
    label: String?,
    contentDesc: String,
    highlighted: Boolean = false,
    highlightColor: Color = MobileTokens.AccentGold,
    onClick: () -> Unit,
    testTagName: String? = null,
) {
    val tint = if (highlighted) highlightColor else Color.White
    Row(
        modifier = Modifier
            .defaultMinSize(minWidth = MobileTokens.MinTouchTarget, minHeight = MobileTokens.MinTouchTarget)
            .then(if (testTagName != null) Modifier.testTag(testTagName) else Modifier)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = contentDesc
            }
            .padding(horizontal = if (label != null) 8.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    ) {
        Box(contentAlignment = Alignment.Center) {
            MobileVectorIcon(
                icon,
                Color(0xA6000000),
                size = 17.dp,
                modifier = Modifier.offset(x = 0.8.dp, y = 1.dp),
            )
            MobileVectorIcon(icon, tint, size = 17.dp)
        }
        if (!label.isNullOrBlank()) {
            CinemaDualShadowText(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = tint,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PortraitPlayerCompanionPanel(
    uiState: MobileUiState,
    playerState: io.github.luissuarez.frama.player.PlayerUiState,
    tracks: io.github.luissuarez.frama.player.TrackCatalog,
    stateHolder: MobileAppStateHolder,
    onPickLocalSubtitle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val plan = uiState.activePlan
    val allOffline by stateHolder.offlineManager.records.collectAsState()
    val isolationProfileId = stateHolder.activeIsolationProfileId()
    val activeServerId = plan?.serverId ?: uiState.activeServer?.id.orEmpty()
    val offlineByEpisodeId = remember(allOffline, isolationProfileId, activeServerId) {
        allOffline.values
            .filter {
                it.profileId == isolationProfileId &&
                    it.serverId == activeServerId &&
                    it.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED
            }
            .associateBy { it.episodeId ?: it.itemId }
    }
    val currentOfflineRec = uiState.playingOfflineRecord ?: plan?.let { p ->
        val recKey = io.github.luissuarez.frama.domain.offlineIsolationKey(
            profileId = isolationProfileId,
            serverId = activeServerId,
            itemId = p.seriesId?.takeIf { it.isNotBlank() } ?: p.itemId,
            episodeId = if (!p.seriesId.isNullOrBlank()) p.itemId else null,
        )
        allOffline[recKey]
    }
    LaunchedEffect(plan?.seriesId) {
        if (!plan?.seriesId.isNullOrBlank() &&
            uiState.playerSeasons.isEmpty() &&
            !uiState.playerSeasonEpisodesLoading
        ) {
            stateHolder.ensurePlayerSeasonsLoaded()
        }
    }

    LazyColumn(
        modifier = modifier
            .background(MobileTokens.Bg)
            .navigationBarsPadding(),
        contentPadding = PaddingValues(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "portrait_meta") {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = plan?.title ?: "正在加载影片…",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = MobileTokens.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (uiState.lastIntroSkipPositionMs != null && !uiState.screenLocked) {
                        Row(
                            modifier = Modifier
                                .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                                .testTag("btn_undo_intro_skip")
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0xFF14141C))
                                .border(1.dp, Color(0x99F5C542), RoundedCornerShape(999.dp))
                                .clickable(role = Role.Button, onClick = stateHolder::undoIntroSkip)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("已跳过片头", fontSize = 12.sp, color = MobileTokens.TextPrimary)
                            Text("撤销", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = MobileTokens.AccentGold)
                        }
                    } else if (plan != null && (plan.introStartMs != null || plan.outroStartMs != null)) {
                        PortraitHeaderSkipPillLeaf(
                            plan = plan,
                            fallbackDurationMs = playerState.durationMs.takeIf { it > 0L } ?: plan.durationMs ?: 0L,
                            hasNextEpisode = uiState.episodeContext.nextEpisode != null,
                            stateHolder = stateHolder,
                            onPlayNextEpisode = {
                                uiState.episodeContext.nextEpisode?.let {
                                    stateHolder.playEpisodePreservingOnlineEdition(it.id)
                                }
                            },
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val badge = plan?.videoBadge?.takeIf { it.isNotBlank() }
                    badge?.let {
                        MobileSpecPill(text = it, textColor = MobileTokens.AccentGold, borderColor = Color(0x73F5C542))
                    }
                    val badgeHasResolution = badge != null &&
                        (badge.contains("4K", ignoreCase = true) ||
                            badge.contains("1080", ignoreCase = true) ||
                            badge.contains("720", ignoreCase = true) ||
                            badge.contains("2160", ignoreCase = true))
                    if (!badgeHasResolution) {
                        playerState.videoResolution?.let { MobileSpecPill(text = it) }
                    }
                    MobileSpecPill(text = "${String.format(Locale.US, "%.2gx", playerState.playbackSpeed)}")
                }
            }
        }

        item(key = "portrait_quick_actions") {
            // Compact 2-row cinema action grid (4 primary + 3 secondary) so ALL 7 core companion
            // tools — including Audio-Only background listening and Offline Cache — stay 100%
            // visible on screen with zero right-edge horizontal clipping.
            val aspectShort = when (uiState.aspectMode) {
                VideoAspectMode.FIT -> "比例"
                VideoAspectMode.FILL -> "铺满"
                VideoAspectMode.RATIO_16_9 -> "16:9"
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PortraitActionGridTile(
                        text = "音轨·字幕",
                        icon = MobileIcon.SUBTITLE,
                        onClick = { stateHolder.openSheet(MobileSheet.PLAYER_TRACKS) },
                        modifier = Modifier.weight(1f),
                    )
                    PortraitActionGridTile(
                        text = "倍速·定时",
                        icon = MobileIcon.SPEED,
                        activeColor = if (kotlin.math.abs(playerState.playbackSpeed - 1.0f) > 0.01f ||
                            uiState.sleepTimerPreset != SleepTimerPreset.OFF
                        ) MobileTokens.AccentGold else null,
                        onClick = { stateHolder.openSheet(MobileSheet.PLAYER_SPEED_SLEEP) },
                        modifier = Modifier.weight(1f),
                    )
                    PortraitActionGridTile(
                        text = aspectShort,
                        icon = MobileIcon.ASPECT,
                        activeColor = if (uiState.aspectMode != VideoAspectMode.FIT) MobileTokens.AccentGold else null,
                        onClick = {
                            val entries = VideoAspectMode.entries
                            val next = entries[(entries.indexOf(uiState.aspectMode) + 1) % entries.size]
                            stateHolder.setAspectMode(next)
                            stateHolder.showToast("画面比例：${next.label}")
                        },
                        modifier = Modifier.weight(1f),
                    )
                    PortraitActionGridTile(
                        text = if (uiState.audioOnlyMode) "恢复画面" else "后台听剧",
                        icon = MobileIcon.HEADPHONES,
                        activeColor = if (uiState.audioOnlyMode) MobileTokens.AccentGold else null,
                        onClick = stateHolder::toggleAudioOnlyMode,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (plan != null) {
                        val isPlayingOfflineNow = uiState.playingOfflineRecord != null
                        val curStatus = currentOfflineRec?.status
                        val matchesActiveSource = isPlayingOfflineNow ||
                            currentOfflineRec == null ||
                            currentOfflineRec.mediaSourceId.isBlank() ||
                            plan.mediaSourceId.isBlank() ||
                            currentOfflineRec.mediaSourceId == plan.mediaSourceId
                        val isCachedSameSource = isPlayingOfflineNow ||
                            (curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED && matchesActiveSource)
                        val isCachedOtherSource = !isPlayingOfflineNow &&
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED &&
                            !matchesActiveSource
                        val offlineLabel = when {
                            isPlayingOfflineNow -> "本地播"
                            isCachedSameSource -> "已缓存"
                            isCachedOtherSource -> "他版缓存"
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.DOWNLOADING ->
                                "${(currentOfflineRec.progressFraction * 100f).toInt().coerceIn(0, 99)}%"
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.QUEUED -> "排队中"
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.PAUSED -> "已暂停"
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.FAILED -> "重试缓存"
                            else -> "离线缓存"
                        }
                        val offlineHighlight = when {
                            isCachedSameSource -> MobileTokens.Success
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.FAILED -> MobileTokens.Error
                            isCachedOtherSource ||
                                curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.DOWNLOADING ||
                                curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.QUEUED ||
                                curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.PAUSED ->
                                MobileTokens.AccentGold
                            else -> null
                        }
                        val offlineBg = when (offlineHighlight) {
                            MobileTokens.Success -> Color(0x244ADE80)
                            MobileTokens.Error -> Color(0x1FFF6B6B)
                            else -> null
                        }
                        val offlineBorder = when (offlineHighlight) {
                            MobileTokens.Success -> Color(0x6B4ADE80)
                            MobileTokens.Error -> Color(0x66FF6B6B)
                            else -> null
                        }
                        val offlineA11yDesc = when {
                            isPlayingOfflineNow -> "当前为本地离线播放，点按打开离线缓存浮卡"
                            isCachedSameSource -> "当前版本已离线缓存，点按打开离线缓存浮卡"
                            isCachedOtherSource -> "本地已缓存其他片源版本，点按打开离线缓存浮卡"
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.DOWNLOADING ->
                                "正在离线缓存，点按打开离线缓存浮卡"
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.QUEUED ->
                                "正在排队等待离线缓存，点按打开离线缓存浮卡"
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.PAUSED ->
                                "离线缓存已暂停，点按打开离线缓存浮卡"
                            curStatus == io.github.luissuarez.frama.domain.OfflineDownloadStatus.FAILED ->
                                "离线缓存失败，点按打开离线缓存浮卡"
                            else -> "离线缓存当前内容，点按打开离线缓存浮卡"
                        }
                        PortraitActionGridTile(
                            text = offlineLabel,
                            icon = if (isCachedSameSource) MobileIcon.CHECK else MobileIcon.DOWNLOAD,
                            contentDesc = offlineA11yDesc,
                            activeColor = offlineHighlight,
                            activeBg = offlineBg,
                            activeBorder = offlineBorder,
                            onClick = { stateHolder.openSheet(MobileSheet.PLAYER_OFFLINE) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    PortraitActionGridTile(
                        text = "导入字幕",
                        icon = MobileIcon.FOLDER_OPEN,
                        onClick = onPickLocalSubtitle,
                        modifier = Modifier.weight(1f),
                    )
                    PortraitActionGridTile(
                        text = "播放详情",
                        icon = MobileIcon.INFO,
                        onClick = { stateHolder.openSheet(MobileSheet.PLAYER_DIAGNOSTICS) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // Episodes companion list (for Series)
        val hasSeries = !plan?.seriesId.isNullOrBlank() || uiState.episodeContext.seasonEpisodes.isNotEmpty()
        val episodes = if (uiState.playerSeasons.isNotEmpty()) {
            uiState.playerSeasonEpisodes
        } else {
            uiState.episodeContext.seasonEpisodes
        }
        if (hasSeries) {
            item(key = "portrait_ep_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("选集列表", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MobileTokens.TextPrimary)
                    if (uiState.playerSeasons.size > 1) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            uiState.playerSeasons.forEach { sn ->
                                val selected = sn.id == uiState.playerSelectedSeasonId
                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(
                                            minWidth = MobileTokens.MinTouchTarget,
                                            minHeight = MobileTokens.MinTouchTarget,
                                        )
                                        .clickable { stateHolder.selectPlayerSeason(sn.id) }
                                        .semantics {
                                            role = Role.Tab
                                            this.selected = selected
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    MobileSpecPill(
                                        text = sn.title,
                                        textColor = if (selected) MobileTokens.AccentGold else MobileTokens.TextSecondary,
                                        borderColor = if (selected) Color(0x88F5C542) else MobileTokens.HairlineSubtle,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (uiState.playerSeasonEpisodesLoading) {
                item(key = "portrait_ep_loading") {
                    Text(
                        "正在加载分集列表…",
                        fontSize = 13.sp,
                        color = MobileTokens.TextMuted,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            } else if (uiState.playerSeasonEpisodesError != null) {
                item(key = "portrait_ep_err") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(uiState.playerSeasonEpisodesError, fontSize = 12.5.sp, color = MobileTokens.Error, modifier = Modifier.weight(1f))
                        uiState.playerSelectedSeasonId?.let { sid ->
                            MobileTonalButton(text = "重试", onClick = { stateHolder.selectPlayerSeason(sid) })
                        }
                    }
                }
            } else {
                items(episodes, key = { "pep_${it.id}" }) { ep ->
                    val isCurrent = ep.id == plan?.itemId
                    Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                        PlayerEpisodeCompactRow(
                            episode = ep,
                            isCurrent = isCurrent,
                            offlineRecord = offlineByEpisodeId[ep.id],
                            onClick = { if (!isCurrent) stateHolder.playEpisodePreservingOnlineEdition(ep.id) },
                        )
                    }
                }
            }
        } else if (uiState.detail != null && uiState.detail.id == plan?.itemId) {
            val movieDetail = uiState.detail
            if (!uiState.kidsBorrowingPersonalServer &&
                (uiState.capabilities.supportsFavoriteToggle || uiState.capabilities.supportsPlayedToggle)
            ) {
                item(key = "portrait_movie_actions") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (uiState.capabilities.supportsFavoriteToggle) {
                            MobileTonalButton(
                                text = if (movieDetail.isFavorite) "已收藏" else "收藏影片",
                                icon = if (movieDetail.isFavorite) MobileIcon.HEART_FILLED else MobileIcon.HEART,
                                activeColor = if (movieDetail.isFavorite) MobileTokens.FavoriteRose else null,
                                activeBg = if (movieDetail.isFavorite) MobileTokens.FavoriteRoseBg else null,
                                activeBorder = if (movieDetail.isFavorite) MobileTokens.FavoriteRoseBorder else null,
                                onClick = stateHolder::toggleDetailFavorite,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (uiState.capabilities.supportsPlayedToggle) {
                            MobileTonalButton(
                                text = if (movieDetail.isPlayed) "已观看" else "标已看",
                                icon = MobileIcon.CHECK,
                                activeColor = if (movieDetail.isPlayed) MobileTokens.Success else null,
                                activeBg = if (movieDetail.isPlayed) Color(0x244ADE80) else null,
                                activeBorder = if (movieDetail.isPlayed) Color(0x6B4ADE80) else null,
                                onClick = stateHolder::toggleDetailPlayed,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            item(key = "portrait_movie_overview") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MobileTokens.Surface)
                        .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("影片简介", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary)
                    Text(
                        text = movieDetail.overview?.takeIf { it.isNotBlank() } ?: "暂无简介",
                        fontSize = 13.sp,
                        color = MobileTokens.TextSecondary,
                    )
                    if (movieDetail.genres.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            movieDetail.genres.take(5).forEach { g -> MobileSpecPill(text = g) }
                        }
                    }
                }
            }
            if (movieDetail.people.isNotEmpty() && !uiState.kidsBorrowingPersonalServer) {
                item(key = "portrait_movie_cast") {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("演职员", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            movieDetail.people.take(10).forEach { person ->
                                Column(
                                    modifier = Modifier
                                        .width(74.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable(role = Role.Button) { stateHolder.openPerson(person.id, person.name) }
                                        .padding(vertical = 2.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clip(CircleShape)
                                            .background(MobileTokens.SurfaceElevated)
                                            .border(1.dp, MobileTokens.HairlineSubtle, CircleShape),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (!person.imageUrl.isNullOrBlank()) {
                                            AsyncImage(
                                                model = person.imageUrl,
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        } else {
                                            Text(
                                                text = person.name.take(1),
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = MobileTokens.TextSecondary,
                                                modifier = Modifier.clearAndSetSemantics {},
                                            )
                                        }
                                    }
                                    Text(
                                        text = person.name,
                                        fontSize = 11.sp,
                                        color = MobileTokens.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else if (plan != null) {
            // Direct launch from Home Continue Watching / Hero or Offline Manager before detail
            // metadata resolves (or fully offline): always show informative movie card (zero dead black void).
            item(key = "portrait_movie_fallback_card") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MobileTokens.Surface)
                        .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val isOfflinePlay = uiState.playingOfflineRecord != null
                    Text(
                        text = if (isOfflinePlay) "本地离线播放" else "正在播放影片",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MobileTokens.TextPrimary,
                    )
                    Text(
                        text = if (isOfflinePlay) {
                            "当前正在离线直读本机缓存文件，免流量播放且已自动记忆音轨、字幕与观影进度。"
                        } else {
                            "已直接进入续播，正在同步影片详情与演职员信息；可点击上方快捷栏切换音轨、字幕、倍速或一键离线缓存。"
                        },
                        fontSize = 12.5.sp,
                        color = MobileTokens.TextSecondary,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val durMs = playerState.durationMs.takeIf { it > 0L } ?: plan.durationMs
                        if (durMs != null && durMs > 0L) {
                            MobileSpecPill(text = "片长 ${formatDurationBadge(durMs)}")
                        }
                        if (isOfflinePlay) {
                            MobileSpecPill(
                                text = "已离线缓存",
                                textColor = MobileTokens.Success,
                                borderColor = Color(0x664ADE80),
                            )
                        }
                        tracks.audioTracks.firstOrNull { it.isSelected }?.let { audio ->
                            MobileSpecPill(text = audio.label)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PortraitHeaderSkipPillLeaf(
    plan: io.github.luissuarez.frama.player.PlaybackPlan,
    fallbackDurationMs: Long,
    hasNextEpisode: Boolean,
    stateHolder: MobileAppStateHolder,
    onPlayNextEpisode: () -> Unit,
) {
    val skipCue by remember(
        stateHolder.playerEngine,
        fallbackDurationMs,
        plan.introStartMs,
        plan.introEndMs,
        plan.outroStartMs,
        hasNextEpisode,
    ) {
        stateHolder.playerEngine.progress
            .map { p ->
                val dur = p.durationMs.takeIf { it > 0L } ?: fallbackDurationMs
                computeSkipCueState(
                    positionMs = p.positionMs,
                    durationMs = dur,
                    introStartMs = plan.introStartMs,
                    introEndMs = plan.introEndMs,
                    outroStartMs = plan.outroStartMs,
                    hasNextEpisode = hasNextEpisode,
                )
            }
            .distinctUntilChanged()
    }.collectAsState(initial = null)
    val cue = skipCue ?: return

    Box(
        modifier = Modifier
            .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
            .clickable(role = Role.Button) {
                if (cue.kind == io.github.luissuarez.frama.domain.SkipCueKind.INTRO) {
                    stateHolder.triggerIntroSkip(cue.targetPositionMs, isAutomatic = false)
                } else {
                    onPlayNextEpisode()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xFF15151E))
                .border(1.dp, Color(0x99F5C542), RoundedCornerShape(999.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            MobileVectorIcon(MobileIcon.SKIP_FORWARD, MobileTokens.AccentGold, size = 13.dp)
            Text(
                text = cue.label,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MobileTokens.TextPrimary,
            )
        }
    }
}

@Composable
private fun PortraitActionGridTile(
    text: String,
    icon: MobileIcon,
    onClick: () -> Unit,
    contentDesc: String? = null,
    activeColor: Color? = null,
    activeBg: Color? = null,
    activeBorder: Color? = null,
    modifier: Modifier = Modifier,
) {
    val contentColor = activeColor ?: MobileTokens.TextPrimary
    val bg = activeBg ?: MobileTokens.SurfaceElevated
    val border = activeBorder ?: if (activeColor != null) activeColor.copy(alpha = 0.55f) else MobileTokens.Hairline
    Column(
        modifier = modifier
            .defaultMinSize(minWidth = MobileTokens.MinTouchTarget, minHeight = 52.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .then(
                if (contentDesc != null) {
                    Modifier.semantics(mergeDescendants = true) { contentDescription = contentDesc }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 6.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        MobileVectorIcon(icon = icon, tint = contentColor, size = 16.dp)
        Text(
            text = text,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Right-side `300dp` rounded translucent glass floating card for landscape phone & tablet playback:
 * - Merges top tabs / season switcher with the 48dp close button in ONE compact header row.
 * - Air gap `10dp`, corner radius `18dp`.
 * - Tablet (full-bleed 16:10) uses translucent frosted obsidian (`0xD912121C`, ~85% opacity) matching
 *   `DESIGN_SYSTEM.md`; 20:9 phone landscape uses high-contrast subtle glass (`0xF014141E`, ~94%) so
 *   crossing the 16:9 video / pillarbox seam stays smooth without harsh two-tone banding.
 */
@Composable
private fun PlayerSideFloatingCard(
    sheet: MobileSheet,
    uiState: MobileUiState,
    playerState: io.github.luissuarez.frama.player.PlayerUiState,
    tracks: io.github.luissuarez.frama.player.TrackCatalog,
    stateHolder: MobileAppStateHolder,
    isTablet: Boolean = false,
    onPickLocalSubtitle: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var trackTab by remember(sheet, uiState.playerTracksInitialTab) {
        mutableStateOf(
            TrackSideTab.entries.getOrElse(uiState.playerTracksInitialTab) { TrackSideTab.AUDIO },
        )
    }
    var remoteSubLang by remember { mutableStateOf("chi") }
    val plan = uiState.activePlan
    val cardScrollState = rememberScrollState()
    val cardPaneTitle = when (sheet) {
        MobileSheet.PLAYER_EPISODES -> "分季选集面板"
        MobileSheet.PLAYER_TRACKS -> "音轨与字幕面板"
        MobileSheet.PLAYER_SPEED_SLEEP -> "倍速、定时与画面面板"
        MobileSheet.PLAYER_DIAGNOSTICS -> "播放与解码信息面板"
        MobileSheet.PLAYER_OFFLINE -> "离线缓存面板"
        else -> "播放设置面板"
    }
    val cardGlassBg = if (isTablet) MobileTokens.PlayerCardGlassTablet else MobileTokens.PlayerCardGlass
    val cardFontScale = androidx.compose.ui.platform.LocalConfiguration.current.fontScale

    Column(
        modifier = modifier
            .semantics { paneTitle = cardPaneTitle }
            .clip(RoundedCornerShape(MobileTokens.LandscapeSideCardCorner))
            .background(cardGlassBg)
            .background(
                Brush.verticalGradient(
                    listOf(Color(0x14FFFFFF), Color.Transparent),
                ),
            )
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(
                    listOf(Color(0x3DFFFFFF), Color(0x1FFFFFFF)),
                ),
                shape = RoundedCornerShape(MobileTokens.LandscapeSideCardCorner),
            )
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent()
                        ev.changes.forEach { it.consume() }
                    }
                }
            },
    ) {
        // Single-row compact header merging Tabs / Seasons + Close button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(start = 10.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                when (sheet) {
                    MobileSheet.PLAYER_TRACKS -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            TrackSideTab.entries.forEach { tab ->
                                val selected = trackTab == tab
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .clickable { trackTab = tab }
                                        .semantics {
                                            role = Role.Tab
                                            this.selected = selected
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 32.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (selected) Color(0x29FFFFFF) else Color.Transparent)
                                            .padding(horizontal = 4.dp, vertical = 4.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = tab.label,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (selected) MobileTokens.TextPrimary else MobileTokens.TextSecondary,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    MobileSheet.PLAYER_EPISODES -> {
                        if (uiState.playerSeasons.size > 1) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                uiState.playerSeasons.forEach { sn ->
                                    val selected = sn.id == uiState.playerSelectedSeasonId
                                    Box(
                                        modifier = Modifier
                                            .defaultMinSize(minWidth = 56.dp, minHeight = 48.dp)
                                            .clickable { stateHolder.selectPlayerSeason(sn.id) }
                                            .semantics {
                                                role = Role.Tab
                                                this.selected = selected
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .heightIn(min = 32.dp)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(if (selected) Color(0x29F5C542) else Color.Transparent)
                                                .border(
                                                    1.dp,
                                                    if (selected) Color(0x73F5C542) else Color.Transparent,
                                                    RoundedCornerShape(999.dp),
                                                )
                                                .padding(horizontal = 10.dp, vertical = 4.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = sn.title,
                                                fontSize = 12.sp,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                color = if (selected) MobileTokens.AccentGold else MobileTokens.TextSecondary,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            val epCount = uiState.playerSeasonEpisodes.ifEmpty { uiState.episodeContext.seasonEpisodes }.size
                            Text(
                                text = "选集 · 共 $epCount 集",
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = MobileTokens.TextPrimary,
                            )
                        }
                    }

                    MobileSheet.PLAYER_SPEED_SLEEP -> {
                        Text("倍速、定时与画面", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = MobileTokens.TextPrimary)
                    }

                    MobileSheet.PLAYER_DIAGNOSTICS -> {
                        Text("播放与解码信息", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = MobileTokens.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    MobileSheet.PLAYER_OFFLINE -> {
                        Text("离线缓存", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = MobileTokens.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    else -> Unit
                }
            }

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onClose)
                    .semantics { contentDescription = "关闭浮卡" },
                contentAlignment = Alignment.Center,
            ) {
                MobileVectorIcon(MobileIcon.CLOSE, MobileTokens.TextSecondary, size = 17.dp)
            }
        }

        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(MobileTokens.HairlineSubtle))

        // Scrollable card body with subtle conditional bottom fade indicator
        Box(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(cardScrollState)
                    .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                when (sheet) {
                    MobileSheet.PLAYER_EPISODES -> {
                        val eps = if (uiState.playerSeasons.isNotEmpty()) {
                            uiState.playerSeasonEpisodes
                        } else {
                            uiState.episodeContext.seasonEpisodes
                        }
                        when {
                            uiState.playerSeasonEpisodesLoading -> {
                                Text("正在加载该季分集…", fontSize = 12.5.sp, color = MobileTokens.TextMuted, modifier = Modifier.padding(8.dp))
                            }
                            uiState.playerSeasonEpisodesError != null -> {
                                Column(
                                    modifier = Modifier.padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(uiState.playerSeasonEpisodesError, fontSize = 12.sp, color = MobileTokens.Error)
                                    uiState.playerSelectedSeasonId?.let { sid ->
                                        MobileTonalButton(text = "重新加载分集", onClick = { stateHolder.selectPlayerSeason(sid) })
                                    }
                                }
                            }
                            eps.isEmpty() -> {
                                Text("当前影片暂无分集列表", fontSize = 12.5.sp, color = MobileTokens.TextMuted, modifier = Modifier.padding(8.dp))
                            }
                            else -> {
                                val allOffline by stateHolder.offlineManager.records.collectAsState()
                                val isoProf = stateHolder.activeIsolationProfileId()
                                val srvId = plan?.serverId ?: uiState.activeServer?.id.orEmpty()
                                val offlineByEpId = remember(allOffline, isoProf, srvId) {
                                    allOffline.values
                                        .filter {
                                            it.profileId == isoProf &&
                                                it.serverId == srvId &&
                                                it.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED
                                        }
                                        .associateBy { it.episodeId ?: it.itemId }
                                }
                                eps.forEach { ep ->
                                    val isCurrent = ep.id == plan?.itemId
                                    val epOfflineRec = offlineByEpId[ep.id]
                                    PlayerEpisodeCompactRow(
                                        episode = ep,
                                        isCurrent = isCurrent,
                                        offlineRecord = epOfflineRec,
                                        onClick = {
                                            if (!isCurrent) {
                                                onClose()
                                                stateHolder.playEpisodePreservingOnlineEdition(ep.id)
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                MobileSheet.PLAYER_TRACKS -> {
                    when (trackTab) {
                        TrackSideTab.AUDIO -> {
                            Text("音频轨道", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextMuted)
                            if (tracks.audioTracks.isEmpty()) {
                                Text("等待音轨信息…", fontSize = 12.sp, color = MobileTokens.TextMuted)
                            } else {
                                tracks.audioTracks.forEach { t ->
                                    val cleanTitle = localizeTrackDisplayLabel(t.label)
                                    val subtitleLine = formatDeduplicatedTrackSubtitle(
                                        title = cleanTitle,
                                        codec = t.codec,
                                        language = t.language,
                                        isAssSubtitle = false,
                                        fallbackLabel = "音频轨道",
                                    )
                                    SideOptionTile(
                                        title = cleanTitle,
                                        subtitle = subtitleLine,
                                        selected = t.isSelected,
                                        onClick = {
                                            stateHolder.playerEngine.selectAudioTrack(t.id)
                                            stateHolder.saveTrackMemory(audioTrackId = t.id)
                                        },
                                    )
                                }
                            }
                            if (uiState.playingOfflineRecord != null) {
                                Text("片源来源", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextMuted)
                                SideOptionTile(
                                    title = "本地离线缓存直读（免流量）",
                                    subtitle = "点按下方按钮可保持进度切换在线版本与高码率原画",
                                    selected = true,
                                    onClick = null,
                                )
                                MobileTonalButton(
                                    text = "切换在线播放 / 查看在线版本",
                                    icon = MobileIcon.PLAY,
                                    onClick = {
                                        onClose()
                                        stateHolder.switchOfflineToOnlinePlayback()
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else if (plan != null && plan.mediaSources.size > 1) {
                                Text("片源版本", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextMuted)
                                plan.mediaSources.forEach { src ->
                                    val selected = src.id == plan.mediaSourceId
                                    val containerTag = src.container?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                                    SideOptionTile(
                                        title = src.name,
                                        subtitle = listOfNotNull(
                                            src.videoBadge,
                                            containerTag,
                                            src.sizeBytes?.let(::formatByteSize),
                                        ).joinToString(" · "),
                                        selected = selected,
                                        onClick = { stateHolder.switchPlaybackSource(src.id) },
                                    )
                                }
                            }
                        }

                        TrackSideTab.SUBTITLE -> {
                            val subDisabled = tracks.subtitleTracks.none { it.isSelected }
                            SideOptionTile(
                                title = "关闭字幕",
                                subtitle = "不显示字幕",
                                selected = subDisabled,
                                onClick = {
                                    stateHolder.playerEngine.selectSubtitleTrack(null)
                                    stateHolder.saveTrackMemory(subtitleOff = true)
                                },
                            )
                            tracks.subtitleTracks.forEach { t ->
                                val cleanTitle = localizeTrackDisplayLabel(t.label)
                                val subtitleLine = formatDeduplicatedTrackSubtitle(
                                    title = cleanTitle,
                                    codec = t.codec,
                                    language = t.language,
                                    isAssSubtitle = t.isAssSubtitle,
                                    fallbackLabel = if (t.isAssSubtitle) "原样特效渲染" else "标准文本字幕",
                                )
                                SideOptionTile(
                                    title = cleanTitle,
                                    subtitle = subtitleLine,
                                    selected = t.isSelected,
                                    onClick = {
                                        stateHolder.playerEngine.selectSubtitleTrack(t.id)
                                        stateHolder.saveTrackMemory(subtitleTrackId = t.id)
                                    },
                                )
                            }

                            if (uiState.playerLocalSubtitles.isNotEmpty()) {
                                Text("已导入本地字幕", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextMuted)
                                uiState.playerLocalSubtitles.forEach { att ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                                            .clip(RoundedCornerShape(11.dp))
                                            .background(Color(0x0DFFFFFF))
                                            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(11.dp))
                                            .padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = att.label,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = MobileTokens.TextPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = att.format.uppercase(Locale.ROOT),
                                                fontSize = 10.5.sp,
                                                color = MobileTokens.TextMuted,
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(48.dp)
                                                .clip(CircleShape)
                                                .clickable(role = Role.Button) {
                                                    stateHolder.removeLocalSubtitleForActivePlayback(att.id)
                                                }
                                                .semantics { contentDescription = "移除本地字幕 ${att.label}" },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            MobileVectorIcon(MobileIcon.TRASH, MobileTokens.Error, size = 16.dp)
                                        }
                                    }
                                }
                            }

                            val canRemoteSearch = uiState.capabilities.supportsRemoteSubtitleSearch &&
                                uiState.playingOfflineRecord == null &&
                                !uiState.kidsBorrowingPersonalServer
                            if (canRemoteSearch) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    listOf("chi" to "中文", "eng" to "英文", "jpn" to "日文").forEach { (code, lb) ->
                                        SideGridTile(
                                            label = lb,
                                            selected = remoteSubLang == code,
                                            onClick = { remoteSubLang = code },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                            if (cardFontScale >= 1.25f && canRemoteSearch) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    MobileTonalButton(
                                        text = "本地导入字幕",
                                        icon = MobileIcon.FOLDER_OPEN,
                                        onClick = onPickLocalSubtitle,
                                        horizontalPadding = 10.dp,
                                        iconSpacing = 6.dp,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    MobileTonalButton(
                                        text = if (uiState.remoteSubtitleSearching) "正在搜索字幕…" else "在线搜索字幕",
                                        icon = MobileIcon.SEARCH,
                                        onClick = { stateHolder.searchRemoteSubtitles(remoteSubLang) },
                                        horizontalPadding = 10.dp,
                                        iconSpacing = 6.dp,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    MobileTonalButton(
                                        text = "本地导入",
                                        icon = MobileIcon.FOLDER_OPEN,
                                        onClick = onPickLocalSubtitle,
                                        horizontalPadding = 8.dp,
                                        iconSpacing = 5.dp,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (canRemoteSearch) {
                                        MobileTonalButton(
                                            text = if (uiState.remoteSubtitleSearching) "搜索中…" else "在线搜索",
                                            icon = MobileIcon.SEARCH,
                                            onClick = { stateHolder.searchRemoteSubtitles(remoteSubLang) },
                                            horizontalPadding = 8.dp,
                                            iconSpacing = 5.dp,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }

                            if (uiState.remoteSubtitleCandidates.isNotEmpty()) {
                                Text("在线候选字幕（共 ${uiState.remoteSubtitleCandidates.size} 条）", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextMuted)
                                uiState.remoteSubtitleCandidates.take(12).forEach { cand ->
                                    val subMeta = buildList {
                                        if (cand.isHashMatch) add("精准匹配")
                                        cand.providerName?.takeIf { it.isNotBlank() }?.let(::add)
                                        cand.format?.takeIf { it.isNotBlank() }?.let(::add)
                                        cand.language?.takeIf { it.isNotBlank() }?.let(::add)
                                        cand.downloadCount?.takeIf { it > 0L }?.let { add("${it}次下载") }
                                    }.joinToString(" · ")
                                    SideOptionTile(
                                        title = cand.name,
                                        subtitle = subMeta,
                                        selected = false,
                                        onClick = { stateHolder.downloadAndReloadRemoteSubtitle(cand) },
                                    )
                                }
                            }
                        }

                        TrackSideTab.SYNC -> {
                            if (uiState.kidsBorrowingPersonalServer) {
                                Text(
                                    text = "儿童只读模式：当前偏移与样式调整仅本次播放生效，不修改主空间默认配置",
                                    fontSize = 11.sp,
                                    color = MobileTokens.TextMuted,
                                )
                            }
                            OffsetStepperCard(
                                title = "音画偏移",
                                valueLabel = "${if (playerState.audioOffsetMs >= 0) "+" else ""}${playerState.audioOffsetMs} ms",
                                leftLabel = "-50ms",
                                rightLabel = "+50ms",
                                onLeft = { stateHolder.playerEngine.setAudioOffsetMs(playerState.audioOffsetMs - 50L) },
                                onReset = { stateHolder.playerEngine.setAudioOffsetMs(0L) },
                                onRight = { stateHolder.playerEngine.setAudioOffsetMs(playerState.audioOffsetMs + 50L) },
                            )
                            OffsetStepperCard(
                                title = "字幕偏移",
                                valueLabel = String.format(Locale.US, "%+.1f s", playerState.subtitleOffsetMs / 1000.0),
                                leftLabel = "-0.5s",
                                rightLabel = "+0.5s",
                                onLeft = { stateHolder.playerEngine.setSubtitleOffsetMs(playerState.subtitleOffsetMs - 500L) },
                                onReset = { stateHolder.playerEngine.setSubtitleOffsetMs(0L) },
                                onRight = { stateHolder.playerEngine.setSubtitleOffsetMs(playerState.subtitleOffsetMs + 500L) },
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                                    .clickable(role = Role.Switch) {
                                        stateHolder.updateCorePreferences(allowSessionOnlyInKidsBorrow = true) {
                                            it.copy(enableAssLibass = !playerState.assLibassEnabled)
                                        }
                                    }
                                    .semantics(mergeDescendants = true) {
                                        stateDescription =
                                            if (playerState.assLibassEnabled) "已开启特效字幕原生渲染" else "已关闭特效字幕原生渲染"
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("特效字幕原生渲染", fontSize = 12.5.sp, color = MobileTokens.TextPrimary)
                                MobileToggleSwitch(
                                    checked = playerState.assLibassEnabled,
                                    onCheckedChange = { enabled ->
                                        stateHolder.updateCorePreferences(allowSessionOnlyInKidsBorrow = true) {
                                            it.copy(enableAssLibass = enabled)
                                        }
                                    },
                                    label = "特效字幕原生渲染开关",
                                    interactive = false,
                                )
                            }
                            Text("标准字幕外观与字号", fontSize = 11.sp, color = MobileTokens.TextMuted)
                            val activeAssNative = playerState.assLibassEnabled &&
                                tracks.subtitleTracks.any { it.isSelected && it.isAssSubtitle }
                            if (activeAssNative) {
                                Text(
                                    text = "当前 ASS 字幕按内封特效原样渲染；下方预设仅作用于 SRT/VTT 标准字幕。",
                                    fontSize = 10.5.sp,
                                    color = MobileTokens.AccentGold,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                                SubtitleStylePreset.entries.forEach { preset ->
                                    val selected = playerState.subtitleAppearance.stylePreset == preset
                                    SideGridTile(
                                        label = preset.label,
                                        selected = selected,
                                        onClick = {
                                            stateHolder.updateCorePreferences(allowSessionOnlyInKidsBorrow = true) {
                                                it.copy(subtitleAppearance = it.subtitleAppearance.copy(stylePreset = preset))
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                                listOf(0.85f to "小", 1.0f to "标准", 1.25f to "大", 1.5f to "特大").forEach { (sc, lb) ->
                                    val selected = kotlin.math.abs(playerState.subtitleAppearance.scale - sc) < 0.05f
                                    SideGridTile(
                                        label = lb,
                                        selected = selected,
                                        onClick = {
                                            stateHolder.updateCorePreferences(allowSessionOnlyInKidsBorrow = true) {
                                                it.copy(subtitleAppearance = it.subtitleAppearance.copy(scale = sc))
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }

                MobileSheet.PLAYER_SPEED_SLEEP -> {
                    Text("播放倍速（0.5x ~ 3.0x）", fontSize = 11.sp, color = MobileTokens.TextMuted)
                    val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f)
                    speeds.chunked(4).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                            row.forEach { sp ->
                                val selected = kotlin.math.abs(playerState.playbackSpeed - sp) < 0.02f
                                SideGridTile(
                                    label = "${String.format(Locale.US, "%.2gx", sp)}",
                                    selected = selected,
                                    onClick = { stateHolder.playerEngine.setSpeed(sp) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    Text("定时关闭（到时自动暂停并保存进度）", fontSize = 11.sp, color = MobileTokens.TextMuted)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                        SleepTimerPreset.entries.forEach { preset ->
                            SideGridTile(
                                label = if (preset == SleepTimerPreset.OFF) "关" else preset.shortLabel,
                                selected = uiState.sleepTimerPreset == preset,
                                onClick = { stateHolder.setSleepTimer(preset) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    PlayerSleepTimerCountdownLeaf(stateHolder)

                    Text("画面比例", fontSize = 11.sp, color = MobileTokens.TextMuted)
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                        VideoAspectMode.entries.forEach { mode ->
                            val compactLabel = when (mode) {
                                VideoAspectMode.FIT -> "原始"
                                VideoAspectMode.FILL -> "铺满"
                                VideoAspectMode.RATIO_16_9 -> "16:9"
                            }
                            SideGridTile(
                                label = compactLabel,
                                selected = uiState.aspectMode == mode,
                                onClick = { stateHolder.setAspectMode(mode) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    val activeSeriesId = plan?.seriesId ?: uiState.episodeContext.seriesId
                    if (!activeSeriesId.isNullOrBlank()) {
                        if (uiState.kidsBorrowingPersonalServer) {
                            Text(
                                text = "儿童只读模式下已锁定自定义片头/片尾跳过时长",
                                fontSize = 11.sp,
                                color = MobileTokens.TextMuted,
                            )
                        } else {
                        val initIntroSec = ((plan?.customIntroEndMs ?: 0L) / 1_000L).toInt().coerceIn(0, 300)
                        val initOutroSec = ((plan?.customOutroDurationMs ?: 0L) / 1_000L).toInt().coerceIn(0, 300)
                        val hasChapterIntro = plan?.chapterIntroEndMs != null && plan.chapterIntroEndMs!! > 0L
                        val hasChapterOutro = plan?.chapterOutroStartMs != null && plan.chapterOutroStartMs!! > 0L
                        var customIntroSec by remember(activeSeriesId, initIntroSec) { mutableIntStateOf(initIntroSec) }
                        var customOutroSec by remember(activeSeriesId, initOutroSec) { mutableIntStateOf(initOutroSec) }
                        OffsetStepperCard(
                            title = "自定义片头跳过",
                            valueLabel = when {
                                customIntroSec > 0 -> "${customIntroSec} 秒"
                                hasChapterIntro -> "跟随章节"
                                else -> "关"
                            },
                            leftLabel = "-15s",
                            rightLabel = "+15s",
                            onLeft = {
                                customIntroSec = (customIntroSec - 15).coerceAtLeast(0)
                                stateHolder.saveCustomSkipPreference(customIntroSec.takeIf { it > 0 }, customOutroSec.takeIf { it > 0 })
                            },
                            onReset = {
                                customIntroSec = 0
                                stateHolder.saveCustomSkipPreference(null, customOutroSec.takeIf { it > 0 })
                            },
                            onRight = {
                                customIntroSec = (customIntroSec + 15).coerceAtMost(300)
                                stateHolder.saveCustomSkipPreference(customIntroSec, customOutroSec.takeIf { it > 0 })
                            },
                        )
                        OffsetStepperCard(
                            title = "自定义片尾提前",
                            valueLabel = when {
                                customOutroSec > 0 -> "剩 ${customOutroSec} 秒"
                                hasChapterOutro -> "跟随章节"
                                else -> "关"
                            },
                            leftLabel = "-15s",
                            rightLabel = "+15s",
                            onLeft = {
                                customOutroSec = (customOutroSec - 15).coerceAtLeast(0)
                                stateHolder.saveCustomSkipPreference(customIntroSec.takeIf { it > 0 }, customOutroSec.takeIf { it > 0 })
                            },
                            onReset = {
                                customOutroSec = 0
                                stateHolder.saveCustomSkipPreference(customIntroSec.takeIf { it > 0 }, null)
                            },
                            onRight = {
                                customOutroSec = (customOutroSec + 15).coerceAtMost(300)
                                stateHolder.saveCustomSkipPreference(customIntroSec.takeIf { it > 0 }, customOutroSec)
                            },
                        )
                        }
                    }

                    MobileTonalButton(
                        text = "查看解码与缓冲详情",
                        icon = MobileIcon.INFO,
                        onClick = { stateHolder.openSheet(MobileSheet.PLAYER_DIAGNOSTICS) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("btn_player_diag"),
                    )
                }

                MobileSheet.PLAYER_DIAGNOSTICS -> {
                    val transportLabel = when (playerState.transport) {
                        TransportState.IDLE -> "空闲"
                        TransportState.READY -> "已就绪"
                        TransportState.BUFFERING -> "缓冲中"
                        TransportState.PLAYING -> "播放中"
                        TransportState.PAUSED -> "已暂停"
                        TransportState.ENDED -> "播放完成"
                        TransportState.ERROR -> "播放异常"
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x0DFFFFFF))
                            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val decName = playerState.activeVideoDecoder.orEmpty()
                        val isSwVideo = decName.contains("c2.android", ignoreCase = true) ||
                            decName.contains("ffmpeg", ignoreCase = true) ||
                            decName.contains("sw", ignoreCase = true)
                        val decodeSummary = when {
                            uiState.audioOnlyMode -> "仅音频听剧模式"
                            decName.isBlank() -> if (playerState.assLibassEnabled) "准备中 · 特效字幕" else "准备中 · 标准字幕"
                            isSwVideo -> if (playerState.assLibassEnabled) "软件解码 · 特效字幕" else "软件解码 · 标准字幕"
                            else -> if (playerState.assLibassEnabled) "硬件直解 · 特效字幕" else "硬件直解 · 标准字幕"
                        }
                        val videoDecDisplay = when {
                            decName.isBlank() -> "探测中"
                            isSwVideo -> "软解 · ${decName.substringAfterLast('.')}"
                            else -> "硬解 · ${decName.substringAfterLast('.')}"
                        }
                        val audioDecRaw = playerState.activeAudioDecoder.orEmpty()
                        val audioDecDisplay = when {
                            audioDecRaw.isBlank() -> "探测中"
                            audioDecRaw.contains("ffmpeg", ignoreCase = true) -> "FFmpeg · PCM/Sonic"
                            else -> "原生 · ${audioDecRaw.substringAfterLast('.')}"
                        }
                        val streamKindLabel = when {
                            uiState.playingOfflineRecord != null -> "本地离线直读"
                            plan?.streamUrl?.contains(".m3u8", ignoreCase = true) == true -> "HLS 自适应串流"
                            else -> "原画直出"
                        }
                        DiagLine("播放模式", decodeSummary)
                        DiagLine("串流方式", streamKindLabel)
                        plan?.videoBadge?.takeIf { it.isNotBlank() }?.let { DiagLine("媒体规格", it) }
                        DiagLine("画面分辨率", playerState.videoResolution ?: "探测中")
                        DiagLine("视频解码器", videoDecDisplay)
                        DiagLine("音频解码器", audioDecDisplay)
                        DiagLine("播放状态", transportLabel)
                        DiagLine("音频偏移", "${playerState.audioOffsetMs} ms")
                        DiagLine("字幕偏移", "${playerState.subtitleOffsetMs} ms")
                    }
                    Text("缓冲策略预设", fontSize = 11.sp, color = MobileTokens.TextMuted)
                    if (uiState.kidsBorrowingPersonalServer) {
                        Text(
                            text = "儿童只读模式：切换仅本次播放生效，不修改主空间默认设置",
                            fontSize = 10.5.sp,
                            color = MobileTokens.TextMuted,
                        )
                    }
                    BufferPreset.entries.forEach { preset ->
                        val (presetTitle, presetDesc) = mobileBufferPresetLabels(preset)
                        SideOptionTile(
                            title = presetTitle,
                            subtitle = presetDesc,
                            selected = playerState.bufferPreset == preset,
                            onClick = {
                                stateHolder.updateCorePreferences(allowSessionOnlyInKidsBorrow = true) {
                                    it.copy(defaultBufferPreset = preset)
                                }
                            },
                        )
                    }
                    val diagSummary = uiState.playbackDiagnosticsSummary
                    val diagCount = diagSummary?.totalSamples ?: 0
                    Text("故障诊断样本（本地脱敏）", fontSize = 11.sp, color = MobileTokens.TextMuted)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(11.dp))
                            .background(Color(0x0DFFFFFF))
                            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(11.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DiagLine("已收集异常样本", "$diagCount 条")
                        diagSummary?.buckets?.firstOrNull()?.let { top ->
                            DiagLine("高频类型", "${top.category} (${top.count})")
                        }
                        if (diagCount > 0 && !uiState.kidsBorrowingPersonalServer) {
                            MobileTonalButton(
                                text = "清空诊断样本",
                                icon = MobileIcon.TRASH,
                                onClick = stateHolder::clearPlaybackDiagnosticsSamples,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                MobileSheet.PLAYER_OFFLINE -> {
                    val allOffline by stateHolder.offlineManager.records.collectAsState()
                    val isoProf = stateHolder.activeIsolationProfileId()
                    val srvId = plan?.serverId ?: uiState.activeServer?.id.orEmpty()
                    val currentKey = if (plan != null && srvId.isNotBlank()) {
                        io.github.luissuarez.frama.domain.offlineIsolationKey(
                            profileId = isoProf,
                            serverId = srvId,
                            itemId = plan.seriesId ?: plan.itemId,
                            episodeId = if (!plan.seriesId.isNullOrBlank()) plan.itemId else null,
                        )
                    } else {
                        null
                    }
                    val rec = uiState.playingOfflineRecord ?: currentKey?.let { allOffline[it] }
                    val isPlayingLocal = uiState.playingOfflineRecord != null
                    val recMatchesActiveSource = rec != null && (
                        isPlayingLocal ||
                            plan == null ||
                            rec.mediaSourceId.isBlank() ||
                            plan.mediaSourceId.isBlank() ||
                            rec.mediaSourceId == plan.mediaSourceId
                        )
                    val wifiOnly = uiState.mobileSettings.wifiOnlyDownload
                    val profileCachedCount = remember(allOffline, isoProf) {
                        allOffline.values.count { it.profileId == isoProf }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x0DFFFFFF))
                            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(12.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val rawTitle = plan?.title ?: "当前播放内容"
                        val titleParts = rawTitle.split(" · ", limit = 2)
                        Text(
                            text = titleParts.first(),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MobileTokens.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (titleParts.size > 1 && titleParts[1].isNotBlank()) {
                            Text(
                                text = titleParts[1],
                                fontSize = 12.sp,
                                color = MobileTokens.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val cachedSpecHint = rec?.mediaSourceName?.takeIf { it.isNotBlank() }
                            ?: rec?.videoBadge?.takeIf { it.isNotBlank() }
                        val statusText = when {
                            isPlayingLocal -> "当前正在本地离线直读（零流量消耗）"
                            rec == null -> "尚未缓存到本地，支持断点续传与通勤无网播放"
                            rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED && !recMatchesActiveSource ->
                                "本地已缓存其他版本${cachedSpecHint?.let { "（$it）" }.orEmpty()}，当前在线版本尚未缓存"
                            rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED ->
                                "已完整缓存当前版本（${formatByteSize(rec.totalBytes ?: rec.downloadedBytes)}）"
                            rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.DOWNLOADING ->
                                "正在缓存 ${(rec.progressFraction * 100).toInt()}%（${formatByteSize(rec.downloadedBytes)}）"
                            rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.PAUSED ->
                                rec.errorMessage ?: "已暂停（保留本地断点）"
                            rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.QUEUED ->
                                "排队等待下载…"
                            else -> rec.errorMessage ?: "下载失败，可点击重试续传"
                        }
                        Text(
                            text = statusText,
                            fontSize = 11.5.sp,
                            color = when {
                                isPlayingLocal || (rec?.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED && recMatchesActiveSource) -> MobileTokens.Success
                                rec?.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED && !recMatchesActiveSource -> MobileTokens.AccentGold
                                rec?.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.FAILED -> MobileTokens.Error
                                else -> MobileTokens.TextSecondary
                            },
                        )
                        if (rec != null &&
                            (rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.DOWNLOADING ||
                                rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.PAUSED)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(99.dp))
                                    .background(Color(0x28FFFFFF)),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .fillMaxWidth(rec.progressFraction.coerceIn(0.02f, 1f))
                                        .background(MobileTokens.AccentGold),
                                )
                            }
                        }
                    }

                    when {
                        isPlayingLocal -> {
                            MobileTonalButton(
                                text = "切换在线版本续播",
                                icon = MobileIcon.PLAY,
                                onClick = {
                                    onClose()
                                    stateHolder.switchOfflineToOnlinePlayback()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        rec == null -> {
                            MobilePrimaryCtaButton(
                                text = "离线缓存当前内容",
                                icon = MobileIcon.DOWNLOAD,
                                onClick = { stateHolder.downloadActivePlayingItem() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED && !recMatchesActiveSource -> {
                            MobilePrimaryCtaButton(
                                text = "缓存当前版本（替换）",
                                icon = MobileIcon.DOWNLOAD,
                                onClick = { stateHolder.downloadActivePlayingItem() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            MobileTonalButton(
                                text = "切换已缓存版本播放",
                                icon = MobileIcon.PLAY,
                                onClick = {
                                    val pos = stateHolder.playerEngine.currentPositionMs()
                                    stateHolder.offlineManager.updatePlaybackProgress(rec.key, pos)
                                    onClose()
                                    stateHolder.playOfflineRecord(
                                        rec.copy(lastPositionMs = pos),
                                        overrideResumePositionMs = pos,
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            MobileTonalButton(
                                text = "删除旧离线缓存",
                                icon = MobileIcon.TRASH,
                                onClick = { stateHolder.requestDeleteOfflineRecord(rec.key) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED -> {
                            MobilePrimaryCtaButton(
                                text = "切换本地离线播放",
                                icon = MobileIcon.PLAY,
                                onClick = {
                                    val pos = stateHolder.playerEngine.currentPositionMs()
                                    stateHolder.offlineManager.updatePlaybackProgress(rec.key, pos)
                                    onClose()
                                    stateHolder.playOfflineRecord(
                                        rec.copy(lastPositionMs = pos),
                                        overrideResumePositionMs = pos,
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            MobileTonalButton(
                                text = "删除此离线缓存",
                                icon = MobileIcon.TRASH,
                                onClick = { stateHolder.requestDeleteOfflineRecord(rec.key) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.DOWNLOADING ||
                            rec.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.QUEUED -> {
                            MobileTonalButton(
                                text = "暂停下载（保留断点）",
                                icon = MobileIcon.PAUSE,
                                onClick = { stateHolder.offlineManager.pauseDownload(rec.key) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            MobileTonalButton(
                                text = "取消并清理断点",
                                icon = MobileIcon.TRASH,
                                onClick = { stateHolder.requestDeleteOfflineRecord(rec.key) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        else -> {
                            MobilePrimaryCtaButton(
                                text = "继续断点续传",
                                icon = MobileIcon.DOWNLOAD,
                                onClick = { stateHolder.downloadActivePlayingItem() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            MobileTonalButton(
                                text = "删除断点文件",
                                icon = MobileIcon.TRASH,
                                onClick = { stateHolder.requestDeleteOfflineRecord(rec.key) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
                            .clip(RoundedCornerShape(11.dp))
                            .background(Color(0x0DFFFFFF))
                            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(11.dp))
                            .clickable { stateHolder.requestToggleWifiOnlyDownload(!wifiOnly) }
                            .semantics(mergeDescendants = true) {
                                role = Role.Switch
                                stateDescription = if (wifiOnly) "已开启" else "已关闭"
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("仅 Wi-Fi 缓存", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary)
                            Text("切入 5G 蜂窝网络时自动暂停", fontSize = 11.sp, color = MobileTokens.TextMuted)
                        }
                        MobileToggleSwitch(
                            checked = wifiOnly,
                            onCheckedChange = { stateHolder.requestToggleWifiOnlyDownload(it) },
                            label = "仅 Wi-Fi 缓存",
                            interactive = false,
                        )
                    }

                    MobileTonalButton(
                        text = "管理全部离线缓存（$profileCachedCount）",
                        icon = MobileIcon.FOLDER_OPEN,
                        onClick = { stateHolder.openSheet(MobileSheet.OFFLINE_MANAGER) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                else -> Unit
            }
            }
            if (cardScrollState.canScrollForward) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(26.dp)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, cardGlassBg),
                            ),
                        ),
                )
            }
        }
    }
}

@Composable
private fun PlayerSleepTimerCountdownLeaf(stateHolder: MobileAppStateHolder) {
    val remaining by stateHolder.sleepTimerRemainingSec.collectAsState()
    remaining?.let { rem ->
        Text(
            text = "剩余 ${rem / 60} 分 ${rem % 60} 秒后自动暂停",
            fontSize = 11.sp,
            color = MobileTokens.AccentGold,
        )
    }
}

@Composable
private fun PlayerEpisodeCompactRow(
    episode: io.github.luissuarez.frama.domain.EpisodeItem,
    isCurrent: Boolean,
    offlineRecord: io.github.luissuarez.frama.domain.OfflineDownloadRecord? = null,
    onClick: () -> Unit,
) {
    val isCachedOffline = offlineRecord?.status == io.github.luissuarez.frama.domain.OfflineDownloadStatus.COMPLETED
    val effectiveResumeMs = MobileAppStateHolder.resolveEffectiveEpisodeResumeMs(
        cloudResumeMs = episode.resumePositionMs,
        offlineRecord = offlineRecord,
    )
    val effectiveDurationMs = episode.durationMs?.takeIf { it > 0L } ?: offlineRecord?.durationMs?.takeIf { it > 0L }
    val resumePct = if (effectiveDurationMs != null && effectiveDurationMs > 0L && effectiveResumeMs > 0L) {
        (effectiveResumeMs.toDouble() / effectiveDurationMs.toDouble() * 100.0).coerceIn(0.0, 100.0)
    } else {
        null
    }
    val effectivePct = maxOf(episode.playedPercentage?.coerceIn(0.0, 100.0) ?: 0.0, resumePct ?: 0.0)
    val watched = effectivePct >= 95.0
    val inProgress = !watched && (effectivePct > 1.0 || effectiveResumeMs > 5_000L)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 54.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(if (isCurrent) Color(0x1CF5C542) else Color(0x0DFFFFFF))
            .border(
                1.dp,
                if (isCurrent) Color(0x88F5C542) else MobileTokens.HairlineSubtle,
                RoundedCornerShape(11.dp),
            )
            .clickable(enabled = !isCurrent, role = Role.Button, onClick = onClick)
            .semantics { selected = isCurrent }
            .padding(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .width(68.dp)
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(7.dp))
                .background(MobileTokens.SurfaceElevated),
        ) {
            if (!episode.posterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = episode.posterUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (watched) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .size(15.dp)
                        .clip(CircleShape)
                        .background(Color(0xCC0A0A0E)),
                    contentAlignment = Alignment.Center,
                ) {
                    MobileVectorIcon(MobileIcon.CHECK, MobileTokens.Success, size = 9.dp)
                }
            }
            if (inProgress) {
                val frac = (effectivePct / 100.0).toFloat().coerceIn(0.04f, 0.98f)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(2.5.dp)
                        .background(Color(0x55000000)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(frac)
                            .background(MobileTokens.AccentGold),
                    )
                }
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val num = episode.episodeNumber?.let { "$it. " }.orEmpty()
            Text(
                text = "$num${episode.title}",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MobileTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = MobileAppStateHolder.formatSeasonEpisodeCode(episode.seasonNumber, episode.episodeNumber),
                        fontSize = 11.sp,
                        color = MobileTokens.TextMuted,
                    )
                    if (isCachedOffline) {
                        Text(
                            text = "已缓存",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = MobileTokens.Success,
                        )
                    }
                }
                Text(
                    text = when {
                        isCurrent -> "播放中"
                        watched -> "已看完"
                        effectiveResumeMs > 5_000L -> formatMobileTimeMs(effectiveResumeMs)
                        else -> formatDurationBadge(episode.durationMs)
                    },
                    fontSize = 11.sp,
                    fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                    color = when {
                        isCurrent -> MobileTokens.AccentGold
                        watched -> MobileTokens.Success
                        else -> MobileTokens.TextMuted
                    },
                )
            }
        }
    }
}

@Composable
private fun SideOptionTile(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
            .clip(RoundedCornerShape(11.dp))
            .background(if (selected) Color(0x1CF5C542) else Color(0x0DFFFFFF))
            .border(
                1.dp,
                if (selected) Color(0x8CF5C542) else MobileTokens.HairlineSubtle,
                RoundedCornerShape(11.dp),
            )
            .then(
                if (onClick != null) {
                    Modifier
                        .clickable(onClick = onClick)
                        .semantics {
                            role = Role.RadioButton
                            this.selected = selected
                        }
                } else {
                    Modifier.semantics(mergeDescendants = true) {}
                },
            )
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) {
                Text(subtitle, fontSize = 11.sp, color = MobileTokens.TextMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(MobileTokens.AccentGold),
                contentAlignment = Alignment.Center,
            ) {
                MobileVectorIcon(MobileIcon.CHECK, MobileTokens.CtaText, size = 12.dp)
            }
        }
    }
}

@Composable
private fun SideGridTile(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    selectable: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = MobileTokens.MinTouchTarget)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Color(0x24F5C542) else Color(0x0EFFFFFF))
            .border(
                1.dp,
                if (selected) Color(0x8FF5C542) else MobileTokens.HairlineSubtle,
                RoundedCornerShape(10.dp),
            )
            .clickable(onClick = onClick)
            .semantics {
                if (selectable) {
                    role = Role.RadioButton
                    this.selected = selected
                } else {
                    role = Role.Button
                }
            }
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) MobileTokens.AccentGold else MobileTokens.TextPrimary,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OffsetStepperCard(
    title: String,
    valueLabel: String,
    leftLabel: String,
    rightLabel: String,
    onLeft: () -> Unit,
    onReset: () -> Unit,
    onRight: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Color(0x0DFFFFFF))
            .border(1.dp, MobileTokens.HairlineSubtle, RoundedCornerShape(11.dp))
            .padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(title, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = MobileTokens.TextPrimary)
            Text(valueLabel, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MobileTokens.AccentGold)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            SideGridTile(label = leftLabel, selected = false, selectable = false, onClick = onLeft, modifier = Modifier.weight(1f))
            SideGridTile(label = "归零", selected = false, selectable = false, onClick = onReset, modifier = Modifier.weight(0.8f))
            SideGridTile(label = rightLabel, selected = false, selectable = false, onClick = onRight, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun DiagLine(key: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(key, fontSize = 11.5.sp, color = MobileTokens.TextMuted)
        Spacer(Modifier.width(8.dp))
        Text(
            text = value,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = MobileTokens.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun localizeTrackDisplayLabel(raw: String): String = raw
    .replace("External", "外挂", ignoreCase = true)
    .replace("Forced", "强制", ignoreCase = true)
    .replace("Default", "默认", ignoreCase = true)

private fun mobileBufferPresetLabels(preset: BufferPreset): Pair<String, String> = when (preset) {
    BufferPreset.FAST_START -> "极速起播" to "0.75 秒快速出画 · 省流秒开"
    BufferPreset.STANDARD_LOW_RAM -> "标准均衡（推荐）" to "兼顾流畅缓冲与低内存占用"
    BufferPreset.HIGH_BITRATE -> "4K 高码率防抖" to "大缓冲池 · 弱网与高码率原盘推荐"
}

/**
 * Pure continuous gesture-to-volume mapper using total drag offset + `roundToInt()` so standard
 * 15-step Android media volume increments smoothly on every slow or fast upward swipe (never
 * deadlocking due to fractional step truncation).
 */
internal fun computeGestureVolumeIndex(
    startFraction: Float,
    deltaUpPx: Float,
    stageHeightPx: Float,
    maxVolume: Int,
): Int {
    val safeHeight = (stageHeightPx * 0.65f).coerceAtLeast(1f)
    val safeMax = maxVolume.coerceAtLeast(1)
    val nextFrac = (startFraction + (deltaUpPx / safeHeight)).coerceIn(0f, 1f)
    return (nextFrac * safeMax).roundToInt().coerceIn(0, safeMax)
}

internal fun computeGestureBrightnessFraction(
    startFraction: Float,
    deltaUpPx: Float,
    stageHeightPx: Float,
): Float {
    val safeHeight = (stageHeightPx * 0.65f).coerceAtLeast(1f)
    return (startFraction + (deltaUpPx / safeHeight)).coerceIn(0.05f, 1.0f)
}

internal fun normalizeSystemBrightnessFraction(
    systemFloatBrightness: Float?,
    systemIntBrightness: Int?,
    deviceMaxIntBrightness: Int?,
): Float {
    if (systemFloatBrightness != null && systemFloatBrightness in 0f..1f) {
        return systemFloatBrightness.coerceIn(0.05f, 1.0f)
    }
    val raw = (systemIntBrightness ?: 128).coerceAtLeast(0)
    val configuredMax = deviceMaxIntBrightness?.takeIf { it >= 255 }
    val maxScale = when {
        configuredMax != null && raw <= configuredMax -> configuredMax.toFloat()
        raw > 4095 -> 16383f
        raw > 1023 -> 4095f
        raw > 255 -> 1023f
        else -> 255f
    }
    return (raw.toFloat() / maxScale).coerceIn(0.05f, 1.0f)
}

private fun readCurrentBrightnessFraction(context: Context, window: android.view.Window?): Float {
    val windowLevel = window?.attributes?.screenBrightness ?: -1f
    if (windowLevel >= 0f) return windowLevel.coerceIn(0.05f, 1.0f)
    // Prefer Android 11+ normalized float brightness (0.0..1.0) so high-nit OLED panels (max 2047/4095/16383)
    // never jump blindingly bright on the first downward swipe in dark-room viewing.
    val floatLevel = runCatching {
        Settings.System.getFloat(context.contentResolver, "screen_brightness_float", -1f)
            .takeIf { it in 0f..1f }
    }.getOrNull()
    val intLevel = runCatching {
        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
    }.getOrNull()
    val systemMax = runCatching {
        val sysRes = android.content.res.Resources.getSystem()
        val id = sysRes.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
        if (id != 0) sysRes.getInteger(id).takeIf { it >= 255 } else null
    }.getOrNull()
    return normalizeSystemBrightnessFraction(
        systemFloatBrightness = floatLevel,
        systemIntBrightness = intLevel,
        deviceMaxIntBrightness = systemMax,
    )
}

/**
 * Map raw Media3/ExoPlayer error messages (which may embed `ERROR_CODE_*` enum constants for TV
 * diagnostics) into natural user-facing Chinese guidance for the mobile playback error modal,
 * keeping low-level diagnostic codes inside the Playback Diagnostics sheet.
 */
internal fun formatFriendlyPlaybackError(
    rawUiError: String?,
    engineErrorMessage: String?,
    failureCategory: io.github.luissuarez.frama.domain.PlaybackFailureCategory?,
): String? {
    val uiErr = rawUiError?.takeIf { it.isNotBlank() }
    if (uiErr != null) {
        return io.github.luissuarez.frama.domain.redactSensitiveText(uiErr)
    }
    val engErr = engineErrorMessage?.takeIf { it.isNotBlank() } ?: return null
    val mapped = when (failureCategory) {
        io.github.luissuarez.frama.domain.PlaybackFailureCategory.DECODER_UNSUPPORTED ->
            "当前设备暂不支持该视频编码，可尝试在片源菜单中切换其他版本。"
        io.github.luissuarez.frama.domain.PlaybackFailureCategory.AUDIO_SINK ->
            "音频输出初始化失败，请尝试切换其他音轨或重新连接耳机。"
        io.github.luissuarez.frama.domain.PlaybackFailureCategory.SUBTITLE_RENDER ->
            "当前外挂或特效字幕渲染异常，可尝试切换其他字幕轨道后重试。"
        io.github.luissuarez.frama.domain.PlaybackFailureCategory.CONTAINER_DEMUX ->
            "媒体封装格式解析失败，文件可能损坏或暂不支持直连播放。"
        io.github.luissuarez.frama.domain.PlaybackFailureCategory.NETWORK_HTTP ->
            "视频流连接中断或服务器响应异常，请检查当前网络线路后重试。"
        io.github.luissuarez.frama.domain.PlaybackFailureCategory.LINK_EXPIRED ->
            "直连播放链接已过期，点击下方「重试起播」将重新获取最新播放地址。"
        io.github.luissuarez.frama.domain.PlaybackFailureCategory.UNKNOWN, null -> {
            if (engErr.contains("ERROR_CODE_", ignoreCase = true)) {
                "播放遇到异常，请检查网络连接或切换片源版本后重试。"
            } else {
                io.github.luissuarez.frama.domain.redactSensitiveText(engErr)
            }
        }
    }
    return mapped
}

internal fun formatDeduplicatedTrackSubtitle(
    title: String,
    codec: String?,
    language: String?,
    isAssSubtitle: Boolean,
    fallbackLabel: String,
): String {
    val lowerTitle = title.lowercase(Locale.ROOT)
    val codecSub = (if (isAssSubtitle) "ASS 特效字幕" else codec)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.takeUnless { meta ->
            val low = meta.lowercase(Locale.ROOT)
            (isAssSubtitle && ("ass" in lowerTitle || "特效字幕" in lowerTitle)) ||
                low in lowerTitle
        }
    val langSub = language?.trim()
        ?.takeIf { it.isNotEmpty() && !it.equals("und", ignoreCase = true) }
        ?.takeUnless { lang ->
            val low = lang.lowercase(Locale.ROOT)
            low in lowerTitle ||
                (low in setOf("zh", "zho", "chi") &&
                    ("中" in lowerTitle || "简" in lowerTitle || "繁" in lowerTitle || "国语" in lowerTitle || "粤语" in lowerTitle || "双语" in lowerTitle)) ||
                (low in setOf("en", "eng") && ("英" in lowerTitle || "english" in lowerTitle)) ||
                (low in setOf("ja", "jpn") && ("日" in lowerTitle || "japanese" in lowerTitle))
        }
    return listOfNotNull(codecSub, langSub)
        .joinToString(" · ")
        .ifBlank { fallbackLabel }
}
