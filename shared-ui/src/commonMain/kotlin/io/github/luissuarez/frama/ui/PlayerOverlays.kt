package io.github.luissuarez.frama.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.platform.currentLocalTimeHHmm
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.PlayerProgressState
import io.github.luissuarez.frama.player.TransportState
import io.github.luissuarez.frama.player.formatNetworkSpeed
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

private val PlayerFloatingTextShadow = Shadow(
    color = Color(0xCC000000),
    offset = Offset(0f, 1.5f),
    blurRadius = 6f,
)

@Composable
internal fun BoxScope.PlayerCenterIndicator(
    resolveLoading: Boolean,
    transport: TransportState,
    progressFlow: StateFlow<PlayerProgressState>,
    drawerVisible: Boolean,
    autoNextVisible: Boolean,
    hasError: Boolean,
) {
    if (resolveLoading || transport == TransportState.BUFFERING) {
        val progress by progressFlow.collectAsState()
        val speedText = if (resolveLoading) {
            null
        } else {
            formatNetworkSpeed(progress.networkSpeedBytesPerSec)
        }
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(
                color = FramaTokens.FocusFill,
                strokeWidth = 3.dp,
                modifier = Modifier.size(34.dp),
            )
            Text(
                text = if (resolveLoading) "正在准备播放流…" else "正在缓冲…",
                style = MaterialTheme.typography.titleMedium.copy(
                    shadow = PlayerFloatingTextShadow,
                ),
                color = FramaTokens.TextPrimary.copy(alpha = 0.96f),
            )
            if (speedText != null) {
                Text(
                    text = speedText,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFeatureSettings = "tnum",
                        fontWeight = FontWeight.SemiBold,
                        shadow = PlayerFloatingTextShadow,
                    ),
                    color = FramaTokens.AccentGold,
                )
            }
        }
    } else if (
        transport == TransportState.PAUSED &&
        !drawerVisible &&
        !autoNextVisible &&
        !hasError
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(74.dp)
                .clip(CircleShape)
                .background(Color(0x94070709))
                .border(1.dp, FramaTokens.Hairline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            FramaVectorIcon(
                kind = FramaIconKind.PLAY,
                tint = Color.White,
                size = 32.dp,
            )
        }
    }
}

@Composable
internal fun BoxScope.PlayerErrorOverlay(
    errorMessage: String,
    canSwitchSource: Boolean,
    retryFocusRequester: FocusRequester,
    onRetry: () -> Unit,
    onSwitchSource: () -> Unit,
    onExit: () -> Unit,
) {
    Column(
        modifier = Modifier
            .align(Alignment.Center)
            .fillMaxWidth(0.62f)
            .clip(RoundedCornerShape(18.dp))
            .background(FramaTokens.SurfaceOverlay)
            .border(1.dp, Color(0x66FF6B6B), RoundedCornerShape(18.dp))
            .padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("无法播放当前视频", style = MaterialTheme.typography.headlineSmall, color = FramaTokens.Error)
        Text(errorMessage, style = MaterialTheme.typography.bodyLarge, color = FramaTokens.TextSecondary)
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CinemaActionButton(
                text = "重试",
                icon = FramaIconKind.REFRESH,
                primary = true,
                modifier = Modifier.focusRequester(retryFocusRequester),
                onClick = onRetry,
            )
            if (canSwitchSource) {
                CinemaActionButton(
                    text = "切换版本源",
                    icon = FramaIconKind.SOURCE,
                    primary = false,
                    onClick = onSwitchSource,
                )
            }
            CinemaActionButton(
                text = "返回",
                primary = false,
                onClick = onExit,
            )
        }
    }
}

@Composable
internal fun BoxScope.PlayerTopBanner(
    text: String,
    topHeaderVisible: Boolean = false,
) {
    Box(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = resolvePlayerTopBannerTopPaddingDp(topHeaderVisible).dp)
            .clip(CompactPillShape)
            .background(FramaTokens.SurfaceOverlay)
            .border(1.dp, FramaTokens.Hairline, CompactPillShape)
            .padding(horizontal = 22.dp, vertical = 9.dp),
    ) {
        Text(
            text = text,
            color = FramaTokens.TextPrimary,
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

/**
 * Isolated observer of high-frequency `progressFlow` for intro/outro chapter markers.
 * Keeps 500ms progress ticks strictly scoped here so PlayerScreen root never recomposes twice a second.
 */
@Composable
internal fun BoxScope.PlayerSkipPromptOverlay(
    progressFlow: StateFlow<PlayerProgressState>,
    activePlan: PlaybackPlan?,
    transport: TransportState,
    autoSkipIntro: Boolean,
    introDismissedForSession: String?,
    outroDismissedForSession: String?,
    autoSkippedIntroForSession: String?,
    hasNextEpisode: Boolean,
    drawerVisible: Boolean,
    autoNextVisible: Boolean,
    hasError: Boolean,
    showUnifiedBottomBar: Boolean,
    skipPromptFocusRequester: FocusRequester,
    onPromptStateChanged: (prompt: SkipPrompt?, visible: Boolean) -> Unit,
    onAutoSkipIntro: (targetMs: Long, playSessionId: String) -> Unit,
    onManualSkipIntro: (targetMs: Long, playSessionId: String?) -> Unit,
    onSkipOutroToNext: (playSessionId: String?) -> Unit,
) {
    val hasMarkers = activePlan != null &&
        ((activePlan.introStartMs != null && activePlan.introEndMs != null) || activePlan.outroStartMs != null)

    if (!hasMarkers) {
        LaunchedEffect(Unit) {
            onPromptStateChanged(null, false)
        }
        return
    }

    val progress by progressFlow.collectAsState()
    val prompt = remember(
        activePlan,
        progress.positionMs,
        transport,
        introDismissedForSession,
        outroDismissedForSession,
        hasNextEpisode,
    ) {
        if (transport != TransportState.PLAYING) {
            null
        } else {
            resolveSkipPrompt(
                plan = activePlan,
                positionMs = progress.positionMs,
                introDismissed = introDismissedForSession == activePlan.playSessionId,
                outroDismissed = outroDismissedForSession == activePlan.playSessionId,
                hasNextEpisode = hasNextEpisode,
            )
        }
    }

    val visible = shouldShowSkipPromptOverlay(
        prompt = prompt,
        autoSkipIntro = autoSkipIntro,
        drawerVisible = drawerVisible,
        autoNextVisible = autoNextVisible,
        hasError = hasError,
    )

    LaunchedEffect(prompt, visible) {
        onPromptStateChanged(prompt, visible)
    }

    LaunchedEffect(prompt, autoSkipIntro, activePlan.playSessionId, autoSkippedIntroForSession) {
        if (autoSkipIntro && prompt is SkipPrompt.SkipIntro &&
            autoSkippedIntroForSession != activePlan.playSessionId
        ) {
            onAutoSkipIntro(prompt.targetMs, activePlan.playSessionId)
        }
    }

    if (prompt != null && visible) {
        val label = when (prompt) {
            is SkipPrompt.SkipIntro -> "跳过片头"
            SkipPrompt.SkipOutroToNext -> "跳过片尾 · 下一集"
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(
                    horizontal = FramaTokens.OverscanHorizontal,
                    vertical = if (showUnifiedBottomBar) 96.dp else 28.dp,
                ),
        ) {
            CinemaActionButton(
                text = label,
                icon = FramaIconKind.SKIP_FORWARD,
                primary = true,
                modifier = Modifier.focusRequester(skipPromptFocusRequester),
                onClick = {
                    when (prompt) {
                        is SkipPrompt.SkipIntro -> onManualSkipIntro(prompt.targetMs, activePlan.playSessionId)
                        SkipPrompt.SkipOutroToNext -> onSkipOutroToNext(activePlan.playSessionId)
                    }
                },
            )
        }
    }
}

@Composable
internal fun BoxScope.PlayerAutoNextOverlay(
    nextEpisode: EpisodeItem,
    secondsRemaining: Int,
    playFocusRequester: FocusRequester,
    onPlayNow: () -> Unit,
    onDismiss: () -> Unit,
) {
    val nextEpLabel = buildString {
        if (nextEpisode.seasonNumber != null && nextEpisode.episodeNumber != null) {
            append("S${nextEpisode.seasonNumber}E${nextEpisode.episodeNumber} · ")
        } else if (nextEpisode.episodeNumber != null) {
            append("第 ${nextEpisode.episodeNumber} 集 · ")
        }
        append(nextEpisode.title)
    }
    Column(
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(horizontal = FramaTokens.OverscanHorizontal, vertical = FramaTokens.OverscanVertical)
            .clip(RoundedCornerShape(18.dp))
            .background(FramaTokens.SurfaceOverlay)
            .border(1.dp, FramaTokens.Hairline, RoundedCornerShape(18.dp))
            .padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "$secondsRemaining 秒后自动播放下一集",
            color = FramaTokens.AccentGold,
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = nextEpLabel,
            style = MaterialTheme.typography.headlineSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CinemaActionButton(
                text = "立即播放",
                icon = FramaIconKind.PLAY,
                primary = true,
                modifier = Modifier.focusRequester(playFocusRequester),
                onClick = onPlayNow,
            )
            CinemaActionButton(
                text = "取消",
                primary = false,
                onClick = onDismiss,
            )
        }
    }
}

@Composable
internal fun PlayerWallClockBadge(
    clockProvider: () -> String = ::currentLocalTimeHHmm,
    remainingMsProvider: (() -> Long)? = null,
    playbackSpeed: Float = 1.0f,
    modifier: Modifier = Modifier,
) {
    var currentTime by remember(clockProvider) { mutableStateOf(clockProvider()) }
    var finishText by remember(clockProvider, playbackSpeed) { mutableStateOf<String?>(null) }

    LaunchedEffect(clockProvider, remainingMsProvider, playbackSpeed) {
        while (true) {
            val now = clockProvider()
            currentTime = now
            finishText = remainingMsProvider?.let { provider ->
                formatEstimatedFinishTimeHHmm(
                    currentTimeHHmm = now,
                    remainingMs = provider(),
                    playbackSpeed = playbackSpeed,
                )
            }
            delay(10_000L)
        }
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = currentTime,
            style = MaterialTheme.typography.titleMedium.copy(
                fontSize = 18.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
                shadow = PlayerFloatingTextShadow,
            ),
            color = FramaTokens.TextPrimary.copy(alpha = 0.95f),
            maxLines = 1,
        )
        if (!finishText.isNullOrBlank()) {
            Text(
                text = finishText.orEmpty(),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFeatureSettings = "tnum",
                    shadow = PlayerFloatingTextShadow,
                ),
                color = FramaTokens.TextPrimary.copy(alpha = 0.72f),
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun BoxScope.PlayerCornerClockPill(
    clockProvider: () -> String = ::currentLocalTimeHHmm,
    remainingMsProvider: (() -> Long)? = null,
    playbackSpeed: Float = 1.0f,
) {
    PlayerWallClockBadge(
        clockProvider = clockProvider,
        remainingMsProvider = remainingMsProvider,
        playbackSpeed = playbackSpeed,
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(top = 24.dp, end = FramaTokens.OverscanHorizontal),
    )
}

@Composable
internal fun BoxScope.PlayerTopHeaderOverlay(
    title: String,
    subtitle: String? = null,
    videoBadge: String?,
    playbackSpeed: Float,
    clockProvider: () -> String = ::currentLocalTimeHHmm,
    remainingMsProvider: (() -> Long)? = null,
) {
    Row(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .background(PlayerTopScrimBrush)
            .padding(
                start = FramaTokens.OverscanHorizontal,
                end = FramaTokens.OverscanHorizontal,
                top = 24.dp,
                bottom = 22.dp,
            ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 16.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (!subtitle.isNullOrBlank() && subtitle != title) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium.copy(shadow = PlayerFloatingTextShadow),
                    color = FramaTokens.AccentGold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall.copy(shadow = PlayerFloatingTextShadow),
                color = FramaTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                videoBadge?.let { PlayerDarkSpecBadge(text = it, accent = true) }
                if (abs(playbackSpeed - 1.0f) > 0.02f) {
                    PlayerDarkSpecBadge(text = formatSpeedShort(playbackSpeed), accent = true)
                }
            }
        }
        PlayerWallClockBadge(
            clockProvider = clockProvider,
            remainingMsProvider = remainingMsProvider,
            playbackSpeed = playbackSpeed,
        )
    }
}

/**
 * Isolated observer of `progressFlow` for the slim unified bottom progress & menu bar.
 * Mounted only while OSD / menu bar is visible; high-frequency 500ms ticks recompose only this bar.
 * Supports D-pad UP from any bottom menu item directly onto the focusable seek bar and DOWN back to menu.
 */
@Composable
internal fun BoxScope.PlayerUnifiedBottomBar(
    progressFlow: StateFlow<PlayerProgressState>,
    fallbackDurationMs: Long,
    previewSeekPositionMs: Long?,
    transport: TransportState,
    playbackSpeed: Float,
    menuState: PlayerMenuState,
    visibleDrawerTabs: List<PlayerDrawerTab>,
    seekBarFocusRequester: FocusRequester,
    menuTabFocusRequesters: Map<PlayerDrawerTab, FocusRequester>,
    onSeekBarFocused: () -> Unit,
    onMoveUpToSeekBar: () -> Unit,
    onMoveDownToMenu: () -> Unit,
    onSeekKeyEvent: (KeyEvent) -> Boolean,
    onTogglePlayPause: () -> Unit,
    onTabFocused: (PlayerDrawerTab) -> Unit,
    onTabClicked: (PlayerDrawerTab) -> Unit,
    onCollapseMenu: () -> Unit,
) {
    val progressState by progressFlow.collectAsState()
    val effectiveDurationMs = progressState.durationMs.takeIf { it > 0L } ?: fallbackDurationMs
    val shownPositionMs = previewSeekPositionMs ?: progressState.positionMs
    val isSeeking = previewSeekPositionMs != null
    val progressFraction = if (effectiveDurationMs > 0L) {
        (shownPositionMs.toFloat() / effectiveDurationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val bufferedFraction = if (effectiveDurationMs > 0L) {
        (progressState.bufferedPositionMs.toFloat() / effectiveDurationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val seekBarFocused = menuState.menuBarVisible && menuState.focusOnSeekBar

    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .background(PlayerBottomUnifiedScrimBrush)
            .padding(
                start = FramaTokens.OverscanHorizontal,
                end = FramaTokens.OverscanHorizontal,
                top = 32.dp,
                bottom = 18.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (isSeeking) {
            val deltaMs = shownPositionMs - progressState.positionMs
            Row(
                modifier = Modifier
                    .clip(CompactPillShape)
                    .background(FramaTokens.SurfaceOverlay)
                    .border(1.dp, FramaTokens.Hairline, CompactPillShape)
                    .padding(horizontal = 14.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = formatDurationMs(shownPositionMs),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = Color.White,
                )
                Text(
                    text = formatSeekDelta(deltaMs),
                    style = MaterialTheme.typography.labelMedium,
                    color = FramaTokens.AccentGold,
                )
            }
        } else if (seekBarFocused) {
            Text(
                text = "左右键快进 / 快退 · 确定键播放 / 暂停 · 向下返回菜单",
                style = MaterialTheme.typography.labelMedium.copy(shadow = PlayerFloatingTextShadow),
                color = FramaTokens.TextPrimary.copy(alpha = 0.84f),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formatDurationMs(shownPositionMs),
                color = if (isSeeking || seekBarFocused) FramaTokens.AccentGold else FramaTokens.TextPrimary,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
            )
            PlayerFocusableSeekBar(
                progress = progressFraction,
                bufferedProgress = bufferedFraction,
                isSeeking = isSeeking,
                interactive = menuState.menuBarVisible,
                seekBarFocusedByState = seekBarFocused,
                focusRequester = seekBarFocusRequester,
                onFocused = onSeekBarFocused,
                onMoveDownToMenu = onMoveDownToMenu,
                onTogglePlayPause = onTogglePlayPause,
                onSeekKeyEvent = onSeekKeyEvent,
                modifier = Modifier.weight(1f),
            )
            val remainingMs = (effectiveDurationMs - shownPositionMs).coerceAtLeast(0L)
            Text(
                text = if (effectiveDurationMs > 0L) {
                    "-${formatDurationMs(remainingMs)} / ${formatDurationMs(effectiveDurationMs)}"
                } else {
                    formatDurationMs(effectiveDurationMs)
                },
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = FramaTokens.TextPrimary.copy(alpha = 0.92f),
            )
        }

        val upToSeekBarModifier = Modifier
            .focusProperties { up = seekBarFocusRequester }
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown && ev.key == Key.DirectionUp) {
                    onMoveUpToSeekBar()
                    return@onPreviewKeyEvent true
                }
                false
            }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayerPlayPauseCircleButton(
                    isPlaying = transport == TransportState.PLAYING,
                    interactive = menuState.menuBarVisible,
                    modifier = if (menuState.menuBarVisible) upToSeekBarModifier else Modifier,
                    onClick = onTogglePlayPause,
                )

                Row(
                    modifier = Modifier.padding(CompactRowPadding),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    visibleDrawerTabs.forEach { tab ->
                        val chipLabel = if (tab == PlayerDrawerTab.SPEED && abs(playbackSpeed - 1.0f) > 0.02f) {
                            formatSpeedShort(playbackSpeed)
                        } else {
                            tab.label
                        }
                        if (menuState.menuBarVisible) {
                            PlayerControlChip(
                                title = chipLabel,
                                icon = tab.icon,
                                selected = menuState.selectedTab == tab && !menuState.focusOnSeekBar,
                                modifier = Modifier
                                    .focusRequester(menuTabFocusRequesters.getValue(tab))
                                    .then(upToSeekBarModifier),
                                onFocused = { onTabFocused(tab) },
                                onClick = { onTabClicked(tab) },
                            )
                        } else {
                            PlayerControlHintPill(
                                title = chipLabel,
                                icon = tab.icon,
                                highlighted = tab == PlayerDrawerTab.SPEED && abs(playbackSpeed - 1.0f) > 0.02f,
                            )
                        }
                    }
                }
            }

            if (menuState.menuBarVisible) {
                PlayerControlChip(
                    title = "收起",
                    selected = false,
                    modifier = upToSeekBarModifier,
                    onClick = onCollapseMenu,
                )
            }
        }
    }
}

@Composable
private fun PlayerFocusableSeekBar(
    progress: Float,
    bufferedProgress: Float,
    isSeeking: Boolean,
    interactive: Boolean,
    seekBarFocusedByState: Boolean,
    focusRequester: FocusRequester,
    onFocused: () -> Unit,
    onMoveDownToMenu: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekKeyEvent: (KeyEvent) -> Boolean,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val active = focused || isSeeking
    val clamped = progress.coerceIn(0f, 1f)
    val clampedBuf = bufferedProgress.coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .height(22.dp)
            .then(
                if (interactive) {
                    Modifier
                        .focusRequester(focusRequester)
                        .focusProperties { canFocus = seekBarFocusedByState }
                        .onFocusChanged { st ->
                            focused = st.isFocused || st.hasFocus
                            if (focused) onFocused()
                        }
                        .onPreviewKeyEvent { ev ->
                            when (ev.key) {
                                Key.DirectionLeft, Key.DirectionRight -> onSeekKeyEvent(ev)
                                Key.DirectionDown -> {
                                    if (ev.type == KeyEventType.KeyDown) {
                                        onMoveDownToMenu()
                                    }
                                    true
                                }
                                Key.DirectionUp -> true
                                Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                                    if (ev.type == KeyEventType.KeyDown) {
                                        onTogglePlayPause()
                                    }
                                    true
                                }
                                else -> false
                            }
                        }
                        .clickable(onClick = onTogglePlayPause)
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(22.dp),
        ) {
            val trackH = if (active) 6.dp.toPx() else 4.dp.toPx()
            val trackTop = (size.height - trackH) / 2f
            val corner = CornerRadius(trackH / 2f, trackH / 2f)

            // Base track
            drawRoundRect(
                color = if (focused) Color(0x52FFFFFF) else Color(0x38FFFFFF),
                topLeft = Offset(0f, trackTop),
                size = Size(size.width, trackH),
                cornerRadius = corner,
            )
            // Buffered segment
            if (clampedBuf > 0f) {
                drawRoundRect(
                    color = Color(0x5CFFFFFF),
                    topLeft = Offset(0f, trackTop),
                    size = Size(size.width * clampedBuf, trackH),
                    cornerRadius = corner,
                )
            }
            // Active played segment
            if (clamped > 0f) {
                drawRoundRect(
                    color = if (focused) FramaTokens.FocusFill else FramaTokens.AccentGold,
                    topLeft = Offset(0f, trackTop),
                    size = Size(size.width * clamped, trackH),
                    cornerRadius = corner,
                )
            }
            // Crisp white thumb indicator when seek bar owns D-pad focus or during seek scrub
            if (active) {
                val thumbRadius = if (focused) 7.5.dp.toPx() else 6.dp.toPx()
                val thumbX = (size.width * clamped).coerceIn(thumbRadius, (size.width - thumbRadius).coerceAtLeast(thumbRadius))
                val center = Offset(thumbX, size.height / 2f)
                drawCircle(
                    color = Color(0x66000000),
                    radius = thumbRadius + 2.dp.toPx(),
                    center = center,
                )
                drawCircle(
                    color = FramaTokens.FocusFill,
                    radius = thumbRadius,
                    center = center,
                )
            }
        }
    }
}

@Composable
private fun PlayerPlayPauseCircleButton(
    isPlaying: Boolean,
    interactive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) 1.08f else 1.0f,
        animationSpec = tween(durationMillis = 120),
        label = "playPauseBtnScale",
    )
    val bg = if (focused) FramaTokens.FocusFill else Color(0x2EFFFFFF)
    val fg = if (focused) FramaTokens.OnFocusFill else FramaTokens.TextPrimary
    Box(
        modifier = modifier
            .size(30.dp)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, if (focused) Color.Transparent else Color(0x36FFFFFF), CircleShape)
            .then(
                if (interactive) {
                    Modifier
                        .onFocusChanged { focused = it.isFocused || it.hasFocus }
                        .clickable(onClick = onClick)
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        FramaVectorIcon(
            kind = if (isPlaying) FramaIconKind.PAUSE else FramaIconKind.PLAY,
            tint = fg,
            size = 13.5.dp,
        )
    }
}

@Composable
internal fun PlayerDarkSpecBadge(
    text: String,
    accent: Boolean = false,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(Color(0xA80A0A0E))
            .border(
                0.75.dp,
                if (accent) FramaTokens.AccentGold.copy(alpha = 0.40f) else Color(0x33FFFFFF),
                RoundedCornerShape(5.dp),
            )
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = if (accent) FramaTokens.AccentGold else FramaTokens.TextPrimary,
            maxLines = 1,
        )
    }
}

@Composable
internal fun PlayerControlChip(
    title: String,
    icon: FramaIconKind? = null,
    selected: Boolean = false,
    onClick: () -> Unit,
    onFocused: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val scaleState = animateFloatAsState(
        targetValue = if (focused) FramaTokens.PosterFocusScale else 1.0f,
        animationSpec = tween(durationMillis = 100),
        label = "playerChipScale",
    )
    val bg = when {
        focused -> FramaTokens.FocusFill
        selected -> Color(0x34FFFFFF)
        else -> Color(0x1CFFFFFF)
    }
    val fg = when {
        focused -> FramaTokens.OnFocusFill
        selected -> FramaTokens.TextPrimary
        else -> FramaTokens.TextPrimary.copy(alpha = 0.84f)
    }
    val borderColor = if (selected && !focused) Color(0x52FFFFFF) else Color.Transparent

    Row(
        modifier = modifier
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(CompactPillShape)
            .background(bg)
            .border(1.dp, borderColor, CompactPillShape)
            .onFocusChanged {
                focused = it.isFocused || it.hasFocus
                if (focused) onFocused()
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) {
            FramaVectorIcon(kind = icon, tint = fg, size = 13.dp)
        }
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun PlayerControlHintPill(
    title: String,
    icon: FramaIconKind,
    highlighted: Boolean = false,
) {
    Row(
        modifier = Modifier
            .clip(CompactPillShape)
            .background(if (highlighted) FramaTokens.AccentGold.copy(alpha = 0.18f) else Color(0x18FFFFFF))
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FramaVectorIcon(
            kind = icon,
            tint = if (highlighted) FramaTokens.AccentGold else FramaTokens.TextPrimary.copy(alpha = 0.74f),
            size = 12.dp,
        )
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = if (highlighted) FramaTokens.AccentGold else FramaTokens.TextPrimary.copy(alpha = 0.74f),
            maxLines = 1,
        )
    }
}
