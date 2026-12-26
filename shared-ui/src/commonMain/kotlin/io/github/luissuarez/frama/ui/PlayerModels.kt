package io.github.luissuarez.frama.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.SubtitleStylePreset
import io.github.luissuarez.frama.player.TransportState
import io.github.luissuarez.frama.player.resolveAdaptiveTargetBufferBytes
import io.github.luissuarez.frama.ui.theme.FramaTokens
import kotlin.math.abs

enum class HostLifecycleEvent {
    STARTED,
    STOPPED,
}

enum class PlayerDrawerTab(
    val label: String,
    val icon: FramaIconKind,
) {
    AUDIO("音轨", FramaIconKind.AUDIO),
    SUBTITLE("字幕", FramaIconKind.SUBTITLE),
    EPISODES("选集", FramaIconKind.EPISODES),
    SKIP("片头尾", FramaIconKind.SKIP_FORWARD),
    SPEED("倍速", FramaIconKind.SPEED),
    SOURCE("版本源", FramaIconKind.SOURCE),
    BUFFER("缓冲", FramaIconKind.BUFFER),
    MORE("更多", FramaIconKind.MORE),
}

/**
 * Frequency-tiered Cinema 3.0 bottom control bar tabs (4~5 pills max instead of crowding 7~8):
 * - High-frequency controls ([EPISODES], [AUDIO], [SUBTITLE], [SPEED]) sit directly on the bar.
 * - Low-frequency controls ([SKIP], [SOURCE], [BUFFER]) live inside [MORE] while remaining directly
 *   reachable via `openPanel(PlayerDrawerTab.SOURCE)` from error recovery.
 */
internal fun resolvePrimaryPlayerBottomTabs(hasEpisodes: Boolean): List<PlayerDrawerTab> =
    if (hasEpisodes) {
        listOf(
            PlayerDrawerTab.EPISODES,
            PlayerDrawerTab.AUDIO,
            PlayerDrawerTab.SUBTITLE,
            PlayerDrawerTab.SPEED,
            PlayerDrawerTab.MORE,
        )
    } else {
        listOf(
            PlayerDrawerTab.AUDIO,
            PlayerDrawerTab.SUBTITLE,
            PlayerDrawerTab.SPEED,
            PlayerDrawerTab.MORE,
        )
    }

internal fun PlayerDrawerTab.isSecondaryMoreTab(): Boolean =
    this == PlayerDrawerTab.SKIP || this == PlayerDrawerTab.SOURCE || this == PlayerDrawerTab.BUFFER

enum class PlayerFocusOwner {
    PLAYER_SURFACE,
    SEEK_BAR,
    MENU_BAR,
    SIDE_PANEL,
    AUTO_NEXT_OVERLAY,
    SKIP_PROMPT_OVERLAY,
    ERROR_DIALOG,
}

sealed interface SkipPrompt {
    data class SkipIntro(val targetMs: Long) : SkipPrompt
    data object SkipOutroToNext : SkipPrompt
}

fun resolveSkipPrompt(
    plan: PlaybackPlan?,
    positionMs: Long,
    introDismissed: Boolean,
    outroDismissed: Boolean,
    hasNextEpisode: Boolean,
): SkipPrompt? {
    if (plan == null) return null
    val introStart = plan.introStartMs
    val introEnd = plan.introEndMs
    if (!introDismissed && introStart != null && introEnd != null &&
        positionMs >= introStart && positionMs + 2_500L < introEnd
    ) {
        return SkipPrompt.SkipIntro(targetMs = introEnd)
    }
    val outroStart = plan.outroStartMs
    if (!outroDismissed && hasNextEpisode && outroStart != null && positionMs >= outroStart) {
        return SkipPrompt.SkipOutroToNext
    }
    return null
}

internal val SUBTITLE_SCALE_OPTIONS = listOf(
    0.75f to "小",
    1.0f to "中",
    1.32f to "大",
    1.65f to "特大",
)

internal val SUBTITLE_POSITION_OPTIONS = listOf(
    0.04f to "低",
    0.08f to "中",
    0.16f to "高",
)

internal val SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
internal val CompactRowPadding = PaddingValues(horizontal = 2.dp, vertical = 3.dp)

internal val PlayerTopScrimBrush = Brush.verticalGradient(
    colors = listOf(Color(0x8C050508), Color(0x38050508), Color.Transparent),
)

internal val PlayerBottomUnifiedScrimBrush = Brush.verticalGradient(
    colors = listOf(Color.Transparent, Color(0x4D050508), Color(0xAE050508)),
)

internal val CompactPillShape = RoundedCornerShape(FramaTokens.PillCorner)
internal val FloatingPanelShape = RoundedCornerShape(18.dp)
internal val SideOptionShape = RoundedCornerShape(11.dp)
internal val SideSegTrackShape = RoundedCornerShape(10.dp)
internal val SideSegCellShape = RoundedCornerShape(8.dp)

internal val FloatingPanelBgBrush = Brush.verticalGradient(
    colors = listOf(Color(0xCC161822), Color(0xD90B0C12)),
)

internal val FloatingPanelBorderBrush = Brush.verticalGradient(
    colors = listOf(Color(0x32FFFFFF), Color(0x10FFFFFF)),
)

internal val PLAYER_FLOATING_PANEL_WIDTH_DP = 280.dp
internal val PLAYER_FLOATING_PANEL_END_MARGIN_DP = 26.dp
internal val PLAYER_FLOATING_PANEL_MAX_HEIGHT_DP = 320.dp
internal const val PLAYER_OSD_AUTO_HIDE_MS = 3_500L
internal const val PLAYER_MENU_BAR_AUTO_HIDE_MS = 5_000L

internal enum class AudioPanelSubTab(val label: String) {
    TRACKS("音轨"),
    SYNC("音画同步"),
}

internal enum class SubtitlePanelSubTab(val label: String) {
    TRACKS("轨道"),
    APPEARANCE("外观与偏移"),
    REMOTE("在线搜"),
}

internal fun visibleSubtitleSubTabs(supportsRemoteSearch: Boolean): List<SubtitlePanelSubTab> =
    if (supportsRemoteSearch) {
        SubtitlePanelSubTab.entries
    } else {
        listOf(SubtitlePanelSubTab.TRACKS, SubtitlePanelSubTab.APPEARANCE)
    }

internal const val MIN_CUSTOM_SKIP_MS: Long = 5_000L
internal const val MAX_CUSTOM_SKIP_MS: Long = 600_000L
private const val MIN_SKIP_GAP_MS: Long = 15_000L
private const val MIN_INTRO_TAIL_MS: Long = 10_000L

internal fun formatSubtitleOffsetBadge(offsetMs: Long): String {
    if (offsetMs == 0L) return "默认 0.0s"
    val absMs = abs(offsetMs)
    val secs = absMs / 1000L
    val hundredths = (absMs % 1000L) / 10L
    val frac = when {
        hundredths == 0L -> "0"
        hundredths % 10L == 0L -> "${hundredths / 10L}"
        else -> hundredths.toString().padStart(2, '0')
    }
    return if (offsetMs > 0L) "+${secs}.${frac}s 延后" else "-${secs}.${frac}s 提前"
}

internal fun formatAudioOffsetBadge(offsetMs: Long): String = when {
    offsetMs == 0L -> "同步 0ms"
    offsetMs > 0L -> "+${offsetMs}ms 声音延后"
    else -> "${offsetMs}ms 声音提前"
}

internal fun formatSkipMarkerDuration(ms: Long?): String =
    ms?.takeIf { it > 0L }?.let(::formatDurationMs) ?: "未设置"

/**
 * Apply user custom per-series intro/outro durations directly onto the active PlaybackPlan
 * using the exact same non-overlapping safety invariants as Rust Core (`resolve_effective_skip_markers`)
 * so changes take immediate effect without restarting the stream or risking skip loops.
 */
internal fun applyCustomSkipToPlan(
    plan: PlaybackPlan,
    customIntroEndMs: Long?,
    customOutroDurationMs: Long?,
    fallbackDurationMs: Long? = null,
    chapterIntroStartMs: Long? = plan.chapterIntroStartMs,
    chapterIntroEndMs: Long? = plan.chapterIntroEndMs,
    chapterOutroStartMs: Long? = plan.chapterOutroStartMs,
): PlaybackPlan {
    val cleanIntro = customIntroEndMs
        ?.takeIf { it >= MIN_CUSTOM_SKIP_MS }
        ?.coerceAtMost(MAX_CUSTOM_SKIP_MS)
    val cleanOutro = customOutroDurationMs
        ?.takeIf { it >= MIN_CUSTOM_SKIP_MS }
        ?.coerceAtMost(MAX_CUSTOM_SKIP_MS)
    val effectiveDuration = plan.durationMs?.takeIf { it > 0L }
        ?: fallbackDurationMs?.takeIf { it > 0L }

    // Mirror Rust Core `resolve_effective_skip_markers` exactly: invalid custom intro falls back
    // to server chapter intro rather than wiping server chapters.
    val (introStart, introEnd) = if (cleanIntro != null) {
        if (effectiveDuration == null || cleanIntro + MIN_INTRO_TAIL_MS < effectiveDuration) {
            0L to cleanIntro
        } else {
            chapterIntroStartMs to chapterIntroEndMs
        }
    } else {
        chapterIntroStartMs to chapterIntroEndMs
    }

    val introFloor = introEnd ?: 0L
    val candidateOutro = if (cleanOutro != null) {
        if (effectiveDuration != null && effectiveDuration > cleanOutro) {
            effectiveDuration - cleanOutro
        } else {
            null
        }
    } else {
        chapterOutroStartMs
    }

    val outroStart = candidateOutro?.takeIf { start ->
        val afterIntro = start >= introFloor + MIN_SKIP_GAP_MS
        val beforeEnd = effectiveDuration == null || start < effectiveDuration
        afterIntro && beforeEnd
    }

    return plan.copy(
        introStartMs = introStart,
        introEndMs = introEnd,
        outroStartMs = outroStart,
        customIntroEndMs = cleanIntro,
        customOutroDurationMs = cleanOutro,
    )
}

/**
 * Guard remote-subtitle download hot-reload so switching episodes, media sources, sessions, or
 * moving the player to background during the download never reloads a stale source (P2-04).
 */
internal fun shouldHotReloadAfterSubtitleDownload(
    targetItemId: String,
    activeItemId: String,
    targetSourceId: String,
    currentSourceId: String?,
    expectedClientSessionId: String,
    activeClientSessionId: String?,
    capturedGeneration: Long,
    currentGeneration: Long,
    isHostStopped: Boolean,
): Boolean =
    !isHostStopped &&
        activeItemId == targetItemId &&
        currentGeneration == capturedGeneration &&
        currentSourceId == targetSourceId &&
        (expectedClientSessionId.isEmpty() || activeClientSessionId == expectedClientSessionId)

internal fun subtitlePositionBadge(fraction: Float): String = when {
    fraction < 0.06f -> "低 4%"
    fraction > 0.12f -> "高 16%"
    else -> "中 8%"
}

internal fun subtitleScaleBadge(scale: Float): String =
    SUBTITLE_SCALE_OPTIONS.minByOrNull { abs(it.first - scale) }?.second ?: "中"

internal fun subtitleStyleShortLabel(preset: SubtitleStylePreset): String = when (preset) {
    SubtitleStylePreset.OUTLINE -> "描边"
    SubtitleStylePreset.SHADOW_BOX -> "黑底"
    SubtitleStylePreset.YELLOW_OUTLINE -> "暖黄"
}

/**
 * Keep the centered transient player status pill clear of the Cinema 3.0 3-row [PlayerTopHeaderOverlay]
 * (series eyebrow + title + video/speed badges) so long titles never collide with toast pills.
 */
internal fun resolvePlayerTopBannerTopPaddingDp(topHeaderVisible: Boolean): Int =
    if (topHeaderVisible) 110 else 30

/**
 * Pure Kotlin finish-time calculator (HH:mm) for the isolated player wall-clock widget.
 * Never subscribes to high-frequency progress on PlayerScreen root.
 */
internal fun formatEstimatedFinishTimeHHmm(
    currentTimeHHmm: String,
    remainingMs: Long,
    playbackSpeed: Float = 1.0f,
): String? {
    if (remainingMs < 60_000L) return null
    val parts = currentTimeHHmm.trim().split(':')
    if (parts.size != 2) return null
    val curHour = parts[0].toIntOrNull() ?: return null
    val curMin = parts[1].toIntOrNull() ?: return null
    if (curHour !in 0..23 || curMin !in 0..59) return null
    val effectiveSpeed = playbackSpeed.coerceIn(0.5f, 3.0f).toDouble()
    val realRemainingMins = ((remainingMs.toDouble() / effectiveSpeed) / 60_000.0).toLong().coerceAtLeast(1L)
    val totalMins = (curHour * 60L + curMin + realRemainingMins) % (24L * 60L)
    val finishH = (totalMins / 60L).toString().padStart(2, '0')
    val finishM = (totalMins % 60L).toString().padStart(2, '0')
    return "预计 $finishH:$finishM 结束"
}

data class AutoNextState(
    val visible: Boolean = false,
    val nextEpisode: EpisodeItem? = null,
    val secondsRemaining: Int = 0,
) {
    fun start(next: EpisodeItem, countdownSeconds: Int = 5): AutoNextState =
        AutoNextState(
            visible = true,
            nextEpisode = next,
            secondsRemaining = countdownSeconds.coerceAtLeast(1),
        )

    fun tick(): AutoNextState =
        if (!visible) this else copy(secondsRemaining = (secondsRemaining - 1).coerceAtLeast(0))

    fun dismiss(): AutoNextState = AutoNextState()
}

/**
 * Three-stage cinema player menu state:
 * 1) Closed (`menuBarVisible = false, panelOpen = false`): unobstructed full-screen playback.
 * 2) Unified bottom bar focused (`menuBarVisible = true, panelOpen = false`): slim progress bar + menu pills
 *    with ZERO inline sub-options underneath. Left/Right highlights tabs; OK opens the floating right card;
 *    inactivity auto-hides the bar back to unobstructed playback.
 * 3) Floating right-side cinema card open (`panelOpen = true`): 280dp rounded obsidian glass sheet floating
 *    at CenterEnd with 26dp right margin and zero redundant side rail, preserving bottom-center subtitle clarity.
 */
data class PlayerMenuState(
    val menuBarVisible: Boolean = false,
    val panelOpen: Boolean = false,
    val selectedTab: PlayerDrawerTab = PlayerDrawerTab.AUDIO,
    val focusOnSeekBar: Boolean = false,
) {
    val drawerVisible: Boolean get() = menuBarVisible || panelOpen

    fun openBar(tab: PlayerDrawerTab = selectedTab): PlayerMenuState =
        copy(menuBarVisible = true, panelOpen = false, selectedTab = tab, focusOnSeekBar = false)

    fun openSeekBar(): PlayerMenuState =
        copy(menuBarVisible = true, panelOpen = false, focusOnSeekBar = true)

    fun focusSeekBar(): PlayerMenuState =
        if (menuBarVisible && !panelOpen) copy(focusOnSeekBar = true) else this

    fun focusMenuBar(tab: PlayerDrawerTab = selectedTab): PlayerMenuState =
        if (menuBarVisible && !panelOpen) copy(selectedTab = tab, focusOnSeekBar = false) else this

    fun openPanel(tab: PlayerDrawerTab = selectedTab): PlayerMenuState =
        copy(menuBarVisible = true, panelOpen = true, selectedTab = tab, focusOnSeekBar = false)

    fun closePanel(): PlayerMenuState =
        copy(menuBarVisible = true, panelOpen = false, focusOnSeekBar = false)

    fun closeAll(): PlayerMenuState =
        copy(menuBarVisible = false, panelOpen = false, focusOnSeekBar = false)

    fun selectTab(tab: PlayerDrawerTab): PlayerMenuState =
        copy(selectedTab = tab, focusOnSeekBar = false)

    fun focusOwner(
        hasError: Boolean,
        autoNextVisible: Boolean = false,
        skipPromptVisible: Boolean = false,
    ): PlayerFocusOwner = when {
        hasError && !drawerVisible -> PlayerFocusOwner.ERROR_DIALOG
        panelOpen -> PlayerFocusOwner.SIDE_PANEL
        menuBarVisible && focusOnSeekBar -> PlayerFocusOwner.SEEK_BAR
        menuBarVisible -> PlayerFocusOwner.MENU_BAR
        autoNextVisible -> PlayerFocusOwner.AUTO_NEXT_OVERLAY
        skipPromptVisible -> PlayerFocusOwner.SKIP_PROMPT_OVERLAY
        else -> PlayerFocusOwner.PLAYER_SURFACE
    }
}

/**
 * Determine auto-hide timeout for player progress bar / bottom control bar during active playback.
 * Returns null while paused, seeking, showing auto-next, or editing inside the right floating sheet.
 */
internal fun resolvePlayerOverlayAutoHideDelayMs(
    osdVisible: Boolean,
    menuState: PlayerMenuState,
    autoNextVisible: Boolean,
    isSeekingPreview: Boolean,
    transport: TransportState,
): Long? {
    if (transport != TransportState.PLAYING) return null
    if (autoNextVisible || isSeekingPreview) return null
    if (menuState.panelOpen) return null
    if (menuState.menuBarVisible) return PLAYER_MENU_BAR_AUTO_HIDE_MS
    if (osdVisible) return PLAYER_OSD_AUTO_HIDE_MS
    return null
}

internal fun formatSeekDelta(deltaMs: Long): String {
    val totalSecs = (abs(deltaMs) / 1000L).coerceAtLeast(1L)
    val sign = if (deltaMs >= 0L) "+" else "-"
    return if (totalSecs >= 60L) {
        val m = totalSecs / 60L
        val s = totalSecs % 60L
        if (s == 0L) "${sign}${m}m" else "${sign}${m}m${s}s"
    } else {
        "${sign}${totalSecs}s"
    }
}

internal fun formatSpeedShort(speed: Float): String = when {
    abs(speed - 0.75f) < 0.02f -> "0.75x"
    abs(speed - 1.0f) < 0.02f -> "1.0x"
    abs(speed - 1.25f) < 0.02f -> "1.25x"
    abs(speed - 1.5f) < 0.02f -> "1.5x"
    abs(speed - 2.0f) < 0.02f -> "2.0x"
    else -> "${speed}x"
}

internal fun playerBufferTitle(preset: BufferPreset): String = when (preset) {
    BufferPreset.STANDARD_LOW_RAM -> "标准缓冲"
    BufferPreset.HIGH_BITRATE -> "高码率防抖"
    BufferPreset.FAST_START -> "极速起播"
}

internal fun playerBufferSubtitle(
    preset: BufferPreset,
    deviceCapabilities: DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(),
): String {
    val effectiveRamMb = deviceCapabilities.totalRamMb.takeIf { it > 0L } ?: 4_096L
    val targetMb = resolveAdaptiveTargetBufferBytes(
        preset = preset,
        maxHeapBytes = 512L * 1024L * 1024L,
        totalRamMb = effectiveRamMb,
    ) / (1024 * 1024)
    return when (preset) {
        BufferPreset.STANDARD_LOW_RAM -> "$targetMb MB · 省内存"
        BufferPreset.HIGH_BITRATE -> if (deviceCapabilities.totalRamMb in 1L..3_300L) {
            "本机安全封顶 $targetMb MB · 4K 推荐"
        } else {
            "最高 $targetMb MB · 4K 推荐"
        }
        BufferPreset.FAST_START -> "0.75 秒秒开 · $targetMb MB"
    }
}

internal const val OUT_OF_BUFFER_SEEK_DEBOUNCE_MS: Long = 260L

/**
 * Determine whether a seek target lies safely inside the currently retained playback buffer
 * (`[currentPositionMs - backBufferWindowMs, bufferedPositionMs]`) so it can commit immediately
 * without triggering an upstream reconnect. Targets outside the buffer window are debounced across
 * rapid D-pad taps to avoid cascading network teardowns.
 */
internal fun shouldCommitSeekImmediately(
    targetMs: Long,
    currentPositionMs: Long,
    bufferedPositionMs: Long,
    backBufferWindowMs: Long,
): Boolean {
    if (targetMs < 0L) return false
    val safeCurrent = currentPositionMs.coerceAtLeast(0L)
    val safeBackWindow = backBufferWindowMs.coerceAtLeast(0L)
    val lowerBound = (safeCurrent - safeBackWindow).coerceAtLeast(0L)
    val upperBound = maxOf(safeCurrent, bufferedPositionMs.coerceAtLeast(0L))
    // Keep a small 500ms margin inside the forward buffered edge so keyframe alignment does not
    // unexpectedly miss the buffer tail and trigger a reconnect mid-tap burst.
    val safeUpper = if (upperBound > safeCurrent + 500L) upperBound - 500L else upperBound
    return targetMs in lowerBound..safeUpper
}

data class PlaybackCardMeta(
    val title: String? = null,
    val subtitle: String? = null,
    val itemType: String? = null,
    val year: Int? = null,
    val rating: Float? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val seriesId: String? = null,
)

data class PlaybackExitSnapshot(
    val itemId: String,
    val positionMs: Long,
    val durationMs: Long?,
    val title: String? = null,
    val subtitle: String? = null,
    val itemType: String? = null,
    val year: Int? = null,
    val rating: Float? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val seriesId: String? = null,
)

internal fun resolveRecoveryPositionMs(
    currentPositionMs: Long,
    activeItemStartPositionMs: Long,
): Long = currentPositionMs.coerceAtLeast(activeItemStartPositionMs).coerceAtLeast(0L)

internal fun shouldShowSkipPromptOverlay(
    prompt: SkipPrompt?,
    autoSkipIntro: Boolean,
    drawerVisible: Boolean,
    autoNextVisible: Boolean,
    hasError: Boolean,
): Boolean {
    if (prompt == null || drawerVisible || autoNextVisible || hasError) return false
    if (autoSkipIntro && prompt is SkipPrompt.SkipIntro) return false
    return true
}

internal fun formatTrackLanguageTag(raw: String?): String? {
    val normalized = raw?.trim()?.uppercase().orEmpty()
    if (normalized.isEmpty()) return null
    if (normalized == "UND" || normalized == "UNKNOWN" || normalized == "NONE") return null
    return normalized
}

internal const val MEDIA_KEY_DEBOUNCE_MS = 280L

internal data class MediaToggleKeyTransition(
    val shouldToggle: Boolean,
    val nextIsKeyHeld: Boolean,
)

/**
 * Guard dedicated play/pause media keys against BOTH repeated KeyDown frames during a long hold
 * (`isKeyHeld`) AND rapid double bounce (`debounceMs`) so one physical hold triggers at most once.
 * Even when a KeyDown is rejected by debounce, `nextIsKeyHeld` transitions to `true` so holding the
 * key past the debounce window cannot later trigger a toggle until a real KeyUp resets it (P2-02).
 */
internal fun evaluateMediaToggleKeyDown(
    isKeyHeld: Boolean,
    elapsedSinceLastMs: Long?,
    debounceMs: Long = MEDIA_KEY_DEBOUNCE_MS,
): MediaToggleKeyTransition {
    val allowed = !isKeyHeld && (elapsedSinceLastMs == null || elapsedSinceLastMs >= debounceMs)
    return MediaToggleKeyTransition(
        shouldToggle = allowed,
        nextIsKeyHeld = true,
    )
}

/**
 * Ensure an in-flight `resolvePlayback` result never starts playback after host moved to background
 * or after a newer playback load superseded it (P2-01).
 */
internal fun shouldStartResolvedPlayback(
    requestGeneration: Long,
    currentGeneration: Long,
    isHostStopped: Boolean,
): Boolean = !isHostStopped && requestGeneration == currentGeneration

/**
 * Merge refreshed [EpisodePlaybackContext] from Rust Core with any initial episode list passed
 * from DetailScreen so transient `getSeasons` / network blips NEVER wipe out the Player's
 * Episodes drawer tab when the active episode is already present in [existing].
 */
internal fun mergeEpisodePlaybackContext(
    existing: EpisodePlaybackContext,
    fetched: EpisodePlaybackContext?,
    activeItemId: String,
): EpisodePlaybackContext {
    if (fetched != null && fetched.seasonEpisodes.isNotEmpty()) {
        return fetched
    }
    val idx = existing.seasonEpisodes.indexOfFirst { it.id == activeItemId }
    if (idx >= 0) {
        return existing.copy(
            seriesId = fetched?.seriesId ?: existing.seriesId,
            seasonId = fetched?.seasonId ?: existing.seasonId,
            nextEpisode = fetched?.nextEpisode ?: existing.seasonEpisodes.getOrNull(idx + 1),
        )
    }
    return fetched ?: EpisodePlaybackContext()
}

/**
 * Determine whether the player wall-clock indicator should be visible:
 * shown whenever OSD / bottom menu bar / right-side floating panel is open and no error dialog is blocking.
 */
internal fun shouldShowPlayerWallClock(
    osdVisible: Boolean,
    menuState: PlayerMenuState,
    autoNextVisible: Boolean,
    hasError: Boolean,
): Boolean {
    if (hasError) return false
    if (menuState.panelOpen) return !autoNextVisible
    return osdVisible || menuState.menuBarVisible
}
