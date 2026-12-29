package io.github.luissuarez.frama.player

import io.github.luissuarez.frama.domain.MediaSourceSummary
import io.github.luissuarez.frama.domain.PlaybackFailureReport
import io.github.luissuarez.frama.domain.RememberedTrackSelection
import io.github.luissuarez.frama.domain.ServerAuthContext
import io.github.luissuarez.frama.domain.StreamTrackMetadata
import io.github.luissuarez.frama.domain.VideoAspectMode
import io.github.luissuarez.frama.domain.redactUrlOriginOnly
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

enum class TransportState {
    IDLE,
    BUFFERING,
    READY,
    PLAYING,
    PAUSED,
    ENDED,
    ERROR,
}

enum class BufferPreset(
    val storageKey: String,
    val label: String,
) {
    STANDARD_LOW_RAM("standard", "标准（64MB · 索尼默认）"),
    HIGH_BITRATE("high_bitrate", "高码率防抖（最高 192MB · 4K 推荐）"),
    FAST_START("fast_start", "极速起播（0.75s）"),
    ;

    companion object {
        fun fromStorageKey(raw: String?): BufferPreset = when (raw?.trim()) {
            HIGH_BITRATE.storageKey -> HIGH_BITRATE
            FAST_START.storageKey -> FAST_START
            else -> STANDARD_LOW_RAM
        }
    }
}

/**
 * Compute a safe Media3 Java-heap target buffer size (in bytes) from the selected [BufferPreset],
 * process Java heap ceiling ([maxHeapBytes] from `Runtime.getRuntime().maxMemory()`), and physical
 * RAM ([totalRamMb] from `ActivityManager.MemoryInfo`).
 *
 * - Protects 3 GB 32-bit TVs (Sony 75X9500H) and non-largeHeap runtimes against OOM / LMK kills.
 * - Lets 4 GB TVs with `largeHeap` (TCL 85T7K, 512 MB heap) buffer up to 192 MB for 4K REMUX.
 */
fun resolveAdaptiveTargetBufferBytes(
    preset: BufferPreset,
    maxHeapBytes: Long,
    totalRamMb: Long,
): Int {
    val mb = 1024L * 1024L
    val desiredBytes = when (preset) {
        BufferPreset.FAST_START -> 48L * mb
        BufferPreset.STANDARD_LOW_RAM -> 64L * mb
        BufferPreset.HIGH_BITRATE -> 192L * mb
    }

    val heapSafeCeiling = if (maxHeapBytes > 0L) {
        val ratioCap = (maxHeapBytes * 45L) / 100L
        val reserveBytes = if (maxHeapBytes <= 256L * mb) 96L * mb else 128L * mb
        val headroomCap = (maxHeapBytes - reserveBytes).coerceAtLeast(32L * mb)
        minOf(ratioCap, headroomCap)
    } else {
        64L * mb
    }

    val ramSafeCeiling = when {
        totalRamMb <= 0L -> 96L * mb
        totalRamMb <= 3_300L -> 96L * mb
        totalRamMb <= 5_000L -> 192L * mb
        else -> 256L * mb
    }

    val safeMax = minOf(heapSafeCeiling, ramSafeCeiling).coerceAtLeast(32L * mb)
    return minOf(desiredBytes, safeMax).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/**
 * Duration parameters for Media3 `DefaultLoadControl` (milliseconds).
 *
 * Invariants guaranteed for all presets:
 * - `0 <= bufferForPlaybackMs <= minBufferMs <= maxBufferMs`
 * - `0 <= bufferForPlaybackAfterRebufferMs <= minBufferMs <= maxBufferMs`
 * - `backBufferMs >= 0`
 */
data class BufferProfileDurations(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val bufferForPlaybackMs: Int,
    val bufferForPlaybackAfterRebufferMs: Int,
    val backBufferMs: Int,
)

/**
 * Resolve startup/rebuffer/back-buffer durations tuned for fast startup and instant rewind:
 * - `HIGH_BITRATE` keeps a deep 90s forward window while trimming startup threshold from 2.5s to 1.2s.
 * - All presets retain a back-buffer window so single -10s D-pad rewinds hit RAM with zero reconnect.
 */
fun resolveBufferProfileDurations(preset: BufferPreset): BufferProfileDurations = when (preset) {
    BufferPreset.STANDARD_LOW_RAM -> BufferProfileDurations(
        minBufferMs = 15_000,
        maxBufferMs = 45_000,
        bufferForPlaybackMs = 1_000,
        bufferForPlaybackAfterRebufferMs = 3_000,
        backBufferMs = 10_000,
    )

    BufferPreset.HIGH_BITRATE -> BufferProfileDurations(
        minBufferMs = 30_000,
        maxBufferMs = 90_000,
        bufferForPlaybackMs = 1_200,
        bufferForPlaybackAfterRebufferMs = 6_000,
        backBufferMs = 15_000,
    )

    BufferPreset.FAST_START -> BufferProfileDurations(
        minBufferMs = 12_000,
        maxBufferMs = 30_000,
        bufferForPlaybackMs = 750,
        bufferForPlaybackAfterRebufferMs = 2_000,
        backBufferMs = 10_000,
    )
}

/**
 * Cap back-buffer retention on 3 GB / non-largeHeap TVs so extra retained frames never squeeze
 * Media3's forward buffer headroom on 4K REMUX streams, while allowing 15s back-buffer on 4 GB+
 * `largeHeap` devices in `HIGH_BITRATE` mode.
 */
fun resolveAdaptiveBackBufferMs(
    preset: BufferPreset,
    maxHeapBytes: Long,
    totalRamMb: Long,
): Int {
    val desired = resolveBufferProfileDurations(preset).backBufferMs
    val mb = 1024L * 1024L
    val lowHeadroom = maxHeapBytes <= 256L * mb || (totalRamMb in 1L..3_300L) || totalRamMb <= 0L
    return if (lowHeadroom) minOf(desired, 10_000) else desired
}

/**
 * Compute an explicit Coil 3 bitmap memory cache ceiling so enabling `android:largeHeap="true"`
 * reserves extra heap headroom strictly for video playback buffering rather than poster growth.
 */
fun resolveImageMemoryCacheBytes(
    maxHeapBytes: Long,
    lowRamMode: Boolean,
): Long {
    val mb = 1024L * 1024L
    val hardCap = if (lowRamMode) 32L * mb else 48L * mb
    val minFloor = if (lowRamMode) 12L * mb else 16L * mb
    if (maxHeapBytes <= 0L) return minFloor
    val percent = if (lowRamMode) 12L else 15L
    val proportional = (maxHeapBytes * percent) / 100L
    return proportional.coerceIn(minFloor, hardCap)
}

enum class SubtitleStylePreset(
    val storageKey: String,
    val label: String,
) {
    OUTLINE("outline", "白字黑边"),
    SHADOW_BOX("shadow_box", "影院黑底"),
    YELLOW_OUTLINE("yellow_outline", "经典黄字"),
    ;

    companion object {
        fun fromStorageKey(raw: String?): SubtitleStylePreset = when (raw?.trim()) {
            SHADOW_BOX.storageKey -> SHADOW_BOX
            YELLOW_OUTLINE.storageKey -> YELLOW_OUTLINE
            else -> OUTLINE
        }
    }
}

data class SubtitleAppearance(
    val scale: Float = 1.0f,
    val bottomPaddingFraction: Float = 0.07f,
    val stylePreset: SubtitleStylePreset = SubtitleStylePreset.OUTLINE,
)

data class TrackInfo(
    val id: String,
    val label: String,
    val language: String?,
    val codec: String?,
    val isSelected: Boolean,
    val isBitmapSubtitle: Boolean = false,
    val isAssSubtitle: Boolean = false,
    val streamIndex: Int = 0,
    val formatId: String? = null,
)

data class TrackCatalog(
    val audioTracks: List<TrackInfo> = emptyList(),
    val subtitleTracks: List<TrackInfo> = emptyList(),
)

data class PlayerProgressState(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val networkSpeedBytesPerSec: Long? = null,
)

data class PlayerUiState(
    val transport: TransportState = TransportState.IDLE,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val subtitleOffsetMs: Long = 0L,
    val audioOffsetMs: Long = 0L,
    val assLibassEnabled: Boolean = true,
    val autoFrameRateEnabled: Boolean = false,
    val videoFrameRateHz: Float? = null,
    val matchedDisplayRefreshHz: Float? = null,
    val bufferPreset: BufferPreset = BufferPreset.STANDARD_LOW_RAM,
    val subtitleAppearance: SubtitleAppearance = SubtitleAppearance(),
    val videoResolution: String? = null,
    val activeVideoDecoder: String? = null,
    val activeAudioDecoder: String? = null,
    val errorMessage: String? = null,
    val recoverableStreamError: Boolean = false,
    val lastFailureReport: PlaybackFailureReport? = null,
    val playWhenReady: Boolean = true,
)

data class PlaybackPlan(
    val itemId: String,
    val title: String,
    val streamUrl: String,
    val playSessionId: String,
    val mediaSourceId: String,
    val resumePositionMs: Long = 0L,
    val durationMs: Long? = null,
    val videoBadge: String? = null,
    val audioTracks: List<StreamTrackMetadata> = emptyList(),
    val subtitleTracks: List<StreamTrackMetadata> = emptyList(),
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    val preferredAudioLanguage: String? = null,
    val preferredSubtitleLanguage: String? = null,
    val rememberedSelection: RememberedTrackSelection? = null,
    val mediaSources: List<MediaSourceSummary> = emptyList(),
    val introStartMs: Long? = null,
    val introEndMs: Long? = null,
    val outroStartMs: Long? = null,
    val customIntroEndMs: Long? = null,
    val customOutroDurationMs: Long? = null,
    val authContext: ServerAuthContext? = null,
    val seriesId: String? = null,
    val serverId: String? = null,
    val clientSessionId: String = "",
    val relayStreamUrl: String? = null,
    val chapterIntroStartMs: Long? = null,
    val chapterIntroEndMs: Long? = null,
    val chapterOutroStartMs: Long? = null,
    val posterUrl: String? = null,
) {
    override fun toString(): String =
        "PlaybackPlan(itemId=$itemId, serverId=$serverId, clientSessionId=$clientSessionId, title=$title, streamUrl=${redactUrlOriginOnly(streamUrl)}, relayStreamUrl=${relayStreamUrl?.let(::redactUrlOriginOnly)}, playSessionId=$playSessionId, mediaSourceId=$mediaSourceId, resumePositionMs=$resumePositionMs)"
}

data class ExternalSubtitle(
    val id: String,
    val label: String,
    val language: String?,
    val format: String,
    val mimeType: String,
    val url: String,
    val relayUrl: String? = null,
) {
    override fun toString(): String =
        "ExternalSubtitle(id=$id, label=$label, language=$language, format=$format, mimeType=$mimeType, url=${redactUrlOriginOnly(url)}, relayUrl=${relayUrl?.let(::redactUrlOriginOnly)})"
}

/**
 * Out-of-band transport control notifications initiated outside Compose UI (e.g. MediaSession,
 * Bluetooth headset, voice assistant, or Android audio-focus loss) so business progress reporting
 * stays synchronized with the native player.
 */
sealed interface ExternalPlayerControlEvent {
    data class PlayPauseChanged(
        val isPaused: Boolean,
        val positionMs: Long,
    ) : ExternalPlayerControlEvent

    data class Seeked(
        val positionMs: Long,
        val isPaused: Boolean,
    ) : ExternalPlayerControlEvent
}

enum class NativePlaybackPhase {
    IDLE,
    BUFFERING,
    READY,
    ENDED,
}

/**
 * Pure Kotlin playback engine abstraction (zero Android SDK or SurfaceView types).
 * V1.0 M2 implements Media3PlayerEngine in androidMain; V2.0 plugs in MpvPlayerEngine.
 */
interface PlayerEngine {
    val state: StateFlow<PlayerUiState>
    val progress: StateFlow<PlayerProgressState>
    val tracks: StateFlow<TrackCatalog>
    val externalControlEvents: Flow<ExternalPlayerControlEvent>
        get() = emptyFlow()

    fun currentPositionMs(): Long
    fun load(plan: PlaybackPlan, startPositionMs: Long, autoPlay: Boolean = true)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun setSpeed(speed: Float)
    fun selectAudioTrack(trackId: String)
    fun selectSubtitleTrack(trackId: String?)
    fun setBufferPreset(preset: BufferPreset)
    fun applySubtitleAppearance(appearance: SubtitleAppearance)
    fun setSubtitleOverlayLift(liftFraction: Float) {}
    fun setSubtitleOffsetMs(offsetMs: Long) {}
    fun setAudioOffsetMs(offsetMs: Long) {}
    fun setAssLibassEnabled(enabled: Boolean) {}
    fun setAutoFrameRateEnabled(enabled: Boolean) {}
    fun setVideoTrackDisabled(disabled: Boolean) {}
    fun setVideoAspectMode(mode: VideoAspectMode) {}
    fun setSubtitleHorizontalAvoidancePx(endPaddingPx: Int) {}
    fun setPreferChineseSubtitle(prefer: Boolean) {}
    fun release()
}

data class AssRenderBudget(
    val glyphCacheCount: Int,
    val memoryCacheMb: Int,
    val maxRenderPixels: Int,
)

/**
 * Cap libass glyph & bitmap cache cleanly for 32-bit / 3GB Android TVs (Sony 75X9500H)
 * while keeping crisp 1080p overlay rendering (4x cheaper than 4K full-frame software bitmaps).
 */
fun selectAssRenderBudget(
    is64BitProcess: Boolean,
    totalRamMb: Long,
): AssRenderBudget = if (!is64BitProcess || totalRamMb <= 3_584L) {
    AssRenderBudget(
        glyphCacheCount = 4_096,
        memoryCacheMb = 32,
        maxRenderPixels = 1_920 * 1_080,
    )
} else {
    AssRenderBudget(
        glyphCacheCount = 8_192,
        memoryCacheMb = 64,
        maxRenderPixels = 1_920 * 1_080,
    )
}

fun isAssSubtitleFormat(mimeType: String?, codec: String?): Boolean {
    fun matches(token: String): Boolean =
        token == "text/x-ssa" ||
            token == "ass" ||
            token == "ssa" ||
            token == "x-ssa" ||
            token.endsWith("/x-ssa") ||
            token.endsWith("/ssa") ||
            token.endsWith("/ass") ||
            token.contains("substation")

    val m = mimeType?.trim()?.lowercase().orEmpty()
    val c = codec?.trim()?.lowercase().orEmpty()
    return matches(m) || matches(c)
}

const val MIN_SUBTITLE_OFFSET_MS: Long = -10_000L
const val MAX_SUBTITLE_OFFSET_MS: Long = 10_000L
const val MIN_AUDIO_OFFSET_MS: Long = -500L
const val MAX_AUDIO_OFFSET_MS: Long = 500L
private const val MEDIA3_TIME_UNSET_US: Long = Long.MIN_VALUE + 1L

fun clampSubtitleOffsetMs(rawMs: Long): Long = rawMs.coerceIn(MIN_SUBTITLE_OFFSET_MS, MAX_SUBTITLE_OFFSET_MS)

fun clampAudioOffsetMs(rawMs: Long): Long = rawMs.coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)

/**
 * Translate ExoPlayer renderer clock positionUs for TextRenderer according to user subtitle offset:
 * - Positive offset (+1000ms = delay subtitles by 1s): TextRenderer sees `positionUs - 1_000_000L`.
 * - Negative offset (-1000ms = advance subtitles by 1s): TextRenderer sees `positionUs + 1_000_000L`.
 */
fun applySubtitleRenderOffsetUs(positionUs: Long, offsetMs: Long): Long {
    if (positionUs == MEDIA3_TIME_UNSET_US) return positionUs
    val clamped = clampSubtitleOffsetMs(offsetMs)
    if (clamped == 0L) return positionUs
    val deltaUs = clamped * 1_000L
    return (positionUs - deltaUs).coerceAtLeast(0L)
}

/**
 * Translate audio renderer MediaClock positionUs according to user A/V sync offset:
 * - Positive offset (+100ms = delay audio relative to video / advance video): clock reports `+100_000L`.
 * - Negative offset (-100ms = advance audio relative to video / hold video): clock reports `-100_000L`.
 */
fun applyAudioClockOffsetUs(clockPositionUs: Long, offsetMs: Long): Long {
    if (clockPositionUs == MEDIA3_TIME_UNSET_US) return clockPositionUs
    val clamped = clampAudioOffsetMs(offsetMs)
    if (clamped == 0L) return clockPositionUs
    val deltaUs = clamped * 1_000L
    return (clockPositionUs + deltaUs).coerceAtLeast(0L)
}

/**
 * Enforce cross-item offset isolation: reset subtitle & audio offsets on initial load or when
 * switching to another movie/episode, while keeping offsets intact during same-item source switch
 * or remote-subtitle hot reload.
 */
fun shouldResetMediaOffsetsForLoad(previousItemId: String?, nextItemId: String): Boolean =
    previousItemId == null || previousItemId != nextItemId

/**
 * Determine whether switching to [speed] requires forcing PCM software decoding (disabling AC3/EAC3/DTS passthrough)
 * so Media3's SonicAudioProcessor can time-stretch audio reliably without silent fallback to 1.0x.
 */
fun shouldForcePcmForPlaybackSpeed(
    speed: Float,
    isAudioPassthrough: Boolean,
    hasAudioDecoder: Boolean,
): Boolean {
    if (kotlin.math.abs(speed - 1.0f) < 0.01f) return false
    return isAudioPassthrough || !hasAudioDecoder
}

/**
 * Compute effective SubtitleView bottom padding so subtitles remain clearly visible above
 * the unified player control bar without locking out user height selection when adjusting styles.
 */
fun computeEffectiveSubtitleBottomPadding(
    baseFraction: Float,
    controlsOverlayLift: Float,
): Float {
    val safeBase = baseFraction.coerceIn(0.03f, 0.30f)
    val safeLift = controlsOverlayLift.coerceIn(0f, 0.36f)
    return maxOf(safeBase, safeLift).coerceIn(0.03f, 0.36f)
}

/**
 * Map overlay lift to `SubtitleView.setBottomPaddingFraction(...)`:
 * - `:android-tv` (`!isMobileDevice`) keeps legacy 1:1 padding for zero regression.
 * - `:android-mobile` (`isMobileDevice`) decouples text SRT bottom padding from the larger ASS
 *   safe-window shrink factor (`0.36f`), lifting SRT cleanly above the bottom SeekBar (`<= 0.205f`)
 *   without floating giant captions into the center of the frame.
 */
fun computeMobileSrtSubtitleBottomPadding(
    baseFraction: Float,
    controlsOverlayLift: Float,
    isMobileDevice: Boolean,
    fontScale: Float = 1.0f,
): Float {
    if (!isMobileDevice) {
        return computeEffectiveSubtitleBottomPadding(baseFraction, controlsOverlayLift)
    }
    val safeBase = baseFraction.coerceIn(0.03f, 0.25f)
    val scaleBonus = if (controlsOverlayLift >= 0.30f && fontScale >= 1.2f) 0.020f else 0f
    val srtLift = (controlsOverlayLift.coerceIn(0f, 0.54f) * 0.70f + scaleBonus).coerceIn(0f, 0.275f)
    return maxOf(safeBase, srtLift).coerceIn(0.03f, 0.275f)
}

data class BitmapCueLayout(
    val sizeFraction: Float,
    val heightFraction: Float?,
    val bottomLineFraction: Float,
)

/**
 * Pure layout calculator for Blu-ray PGS / VobSub bitmap subtitles so user size scale
 * and vertical position settings take visible effect even for image-based subtitle tracks.
 */
fun computeBitmapCueLayout(
    originalSizeFraction: Float?,
    originalHeightFraction: Float?,
    scale: Float,
    effectiveBottomPadding: Float,
): BitmapCueLayout {
    val safeScale = scale.coerceIn(0.7f, 1.8f)
    val baseSize = (originalSizeFraction?.takeIf { it > 0f && it <= 1f } ?: 0.55f)
    val scaledSize = (baseSize * safeScale).coerceIn(0.18f, 0.94f)
    val scaledHeight = originalHeightFraction
        ?.takeIf { it > 0f && it <= 1f }
        ?.let { (it * safeScale).coerceIn(0.04f, 0.42f) }
    val bottomLine = (1f - effectiveBottomPadding.coerceIn(0.03f, 0.36f)).coerceIn(0.55f, 0.96f)
    return BitmapCueLayout(
        sizeFraction = scaledSize,
        heightFraction = scaledHeight,
        bottomLineFraction = bottomLine,
    )
}

private val LOOPBACK_RELAY_URL_REGEX = Regex(
    pattern = "^http://127\\.0\\.0\\.1:(\\d{1,5})/r/([0-9a-f]{32})$",
)

/**
 * Strictly validate an allowlisted Rust loopback media relay URL (`http://127.0.0.1:<port>/r/<32hex>`).
 * Rejects userinfo (`@`), lookalike hosts (`127.0.0.1.evil.com`), extra path segments, queries, or fragments.
 */
fun isLoopbackRelayUrl(url: String?): Boolean {
    val trimmed = url?.trim() ?: return false
    val match = LOOPBACK_RELAY_URL_REGEX.matchEntire(trimmed) ?: return false
    val port = match.groupValues[1].toIntOrNull() ?: return false
    return port in 1..65535
}

fun selectEffectivePlaybackUrl(plan: PlaybackPlan): String =
    plan.relayStreamUrl?.trim()?.takeIf(::isLoopbackRelayUrl) ?: plan.streamUrl

fun selectEffectiveSubtitleUrl(sub: ExternalSubtitle): String =
    sub.relayUrl?.trim()?.takeIf(::isLoopbackRelayUrl) ?: sub.url

/**
 * True when both the main media stream and every attached external subtitle resolve to valid
 * loopback relay grants, meaning the native Android HTTP stack needs ZERO origin auth credentials.
 */
fun planUsesLoopbackRelayOnly(plan: PlaybackPlan): Boolean =
    isLoopbackRelayUrl(selectEffectivePlaybackUrl(plan)) &&
        plan.externalSubtitles.all { isLoopbackRelayUrl(selectEffectiveSubtitleUrl(it)) }

/**
 * Pure Kotlin sliding-window throughput estimator used by native player TransferListeners
 * to report live media download speed during buffering without locking the IO thread.
 */
class TransferSpeedEstimator(
    private val windowMs: Long = 1_500L,
    private val idleResetMs: Long = 1_500L,
) {
    private data class Sample(val timestampMs: Long, val totalBytes: Long)

    private val history = ArrayDeque<Sample>()
    private var lastByteAdvanceMs: Long = -1L
    private var lastObservedBytes: Long = 0L

    fun reset() {
        history.clear()
        lastByteAdvanceMs = -1L
        lastObservedBytes = 0L
    }

    fun sample(totalBytes: Long, nowMs: Long): Long? {
        val safeBytes = totalBytes.coerceAtLeast(0L)
        if (history.isEmpty()) {
            history.addLast(Sample(nowMs, safeBytes))
            lastObservedBytes = safeBytes
            lastByteAdvanceMs = if (safeBytes > 0L) nowMs else -1L
            return null
        }

        if (safeBytes < lastObservedBytes) {
            // Counter reset between loads.
            history.clear()
            history.addLast(Sample(nowMs, safeBytes))
            lastObservedBytes = safeBytes
            lastByteAdvanceMs = if (safeBytes > 0L) nowMs else -1L
            return null
        }

        if (safeBytes > lastObservedBytes) {
            lastByteAdvanceMs = nowMs
            lastObservedBytes = safeBytes
        }

        history.addLast(Sample(nowMs, safeBytes))
        while (history.size > 2 && nowMs - history.first().timestampMs > windowMs) {
            history.removeFirst()
        }

        if (lastByteAdvanceMs < 0L) {
            return 0L
        }
        if (nowMs - lastByteAdvanceMs > idleResetMs) {
            return 0L
        }

        val oldest = history.first()
        val elapsedMs = (nowMs - oldest.timestampMs).coerceAtLeast(1L)
        val deltaBytes = (safeBytes - oldest.totalBytes).coerceAtLeast(0L)
        return (deltaBytes * 1_000L) / elapsedMs
    }
}

/**
 * Format raw transfer throughput (bytes/sec) into a compact TV-legible string (e.g. `840 KB/s`, `12.4 MB/s`).
 */
fun formatNetworkSpeed(bytesPerSec: Long?): String? {
    val bps = bytesPerSec ?: return null
    if (bps <= 0L) return "0 KB/s"
    if (bps < 1_024L) return "$bps B/s"
    val mbBytes = 1_024L * 1_024L
    if (bps < mbBytes) {
        val kb = bps / 1_024L
        return "$kb KB/s"
    }
    val tenthsMb = ((bps * 10L) + (mbBytes / 2L)) / mbBytes
    return "${tenthsMb / 10L}.${tenthsMb % 10L} MB/s"
}

/**
 * Returns true when [url] points to an HLS `.m3u8` playlist (including query strings).
 */
fun isHlsStreamUrl(url: String): Boolean {
    val lower = url.trim().lowercase()
    val pathPart = lower.substringBefore('?').substringBefore('#')
    return pathPart.endsWith(".m3u8") || ".m3u8?" in lower || ".m3u8&" in lower
}

/**
 * Decide whether a hot-reload (e.g. after downloading a remote subtitle) should auto-play.
 * Uses native `playWhenReady` so pausing and then seeking (leaving transport in `BUFFERING`
 * with `playWhenReady == false`) still preserves the user's paused intent (P2-02).
 */
fun shouldAutoPlayOnHotReload(
    playWhenReady: Boolean,
    transport: TransportState,
): Boolean = playWhenReady && transport != TransportState.PAUSED && transport != TransportState.ENDED

/**
 * Decide whether the libass overlay needs an explicit paused-frame redraw pulse.
 * When `AssHandler` is recreated while paused (e.g. toggling standard -> libass without
 * resuming), ExoPlayer does not advance renderer frames and `AssHandler.setVideoTime`
 * skips identical timestamps or non-zero frame periods, leaving the static frame blank until
 * playback resumes unless the registered overlay callback is explicitly pulsed.
 */
fun shouldForcePausedAssOverlayRefresh(
    assEnabled: Boolean,
    phase: NativePlaybackPhase,
    playWhenReady: Boolean,
): Boolean = assEnabled && phase == NativePlaybackPhase.READY && !playWhenReady

/**
 * Resolve next UI transport state from native player phase, preserving an active ERROR state
 * across ExoPlayer's subsequent `onPlayerError -> STATE_IDLE` callback so auto-recovery and
 * the error dialog are never silently wiped out.
 */
fun resolveTransportStateAfterNativeChange(
    currentTransport: TransportState,
    phase: NativePlaybackPhase,
    playWhenReady: Boolean,
    isPlaying: Boolean,
    isSuppressed: Boolean = false,
): TransportState = when (phase) {
    NativePlaybackPhase.IDLE -> if (currentTransport == TransportState.ERROR) {
        TransportState.ERROR
    } else {
        TransportState.IDLE
    }
    NativePlaybackPhase.BUFFERING -> TransportState.BUFFERING
    NativePlaybackPhase.READY -> when {
        isPlaying -> TransportState.PLAYING
        isSuppressed -> TransportState.PAUSED
        playWhenReady -> TransportState.PLAYING
        else -> TransportState.PAUSED
    }
    NativePlaybackPhase.ENDED -> TransportState.ENDED
}

/**
 * Prefer per-session auth bound to the active PlaybackPlan and enforce `expectedServerId`
 * matching so switching servers/profiles in the background can NEVER pair Server A's stream URL
 * with Server B's auth token (P1-03).
 * When `expectedServerId` is unbound/null, never fall back to mutable global auth.
 */
fun resolveSessionPlaybackAuth(
    expectedServerId: String?,
    sessionAuth: ServerAuthContext?,
    fallbackProvider: () -> ServerAuthContext?,
): ServerAuthContext? {
    val expected = expectedServerId?.trim()?.takeIf { it.isNotEmpty() }
    if (expected != null) {
        if (sessionAuth != null && sessionAuth.serverId == expected) {
            return sessionAuth
        }
        return fallbackProvider()?.takeIf { it.serverId == expected }
    }
    return sessionAuth
}

sealed interface SubtitleTrackResolution {
    data object KeepDefault : SubtitleTrackResolution
    data object Disable : SubtitleTrackResolution
    data class Select(val trackId: String, val exactMatch: Boolean) : SubtitleTrackResolution
}

private val CHINESE_LANG_ALIASES = setOf(
    "zh", "chi", "zho", "zh-cn", "zh-hans", "zh-tw", "zh-hant", "chs", "cht", "cmn", "yue",
)

private fun normalizeTrackLanguage(raw: String?): String? {
    val cleaned = raw?.trim()?.lowercase().orEmpty()
    if (cleaned.isEmpty() || cleaned == "und" || cleaned == "unknown" || cleaned == "none") return null
    return cleaned
}

private fun languagesCompatible(candidateLang: String?, targetLang: String?): Boolean {
    val c = normalizeTrackLanguage(candidateLang) ?: return false
    val t = normalizeTrackLanguage(targetLang) ?: return false
    if (c == t || c.startsWith("$t-") || t.startsWith("$c-")) return true
    return c in CHINESE_LANG_ALIASES && t in CHINESE_LANG_ALIASES
}

private fun extractAudioTraitTags(label: String?): Set<String> {
    val lower = label?.lowercase().orEmpty()
    if (lower.isEmpty()) return emptySet()
    val tags = mutableSetOf<String>()
    if ("粤" in lower || "cantonese" in lower || "yue" in lower) tags += "cantonese"
    if ("国语" in lower || "普通话" in lower || "mandarin" in lower || "cmn" in lower) tags += "mandarin"
    if ("日" in lower || "japanese" in lower || "jpn" in lower) tags += "japanese"
    if ("英" in lower || "english" in lower || "eng" in lower) tags += "english"
    if ("韩" in lower || "korean" in lower || "kor" in lower) tags += "korean"
    if ("评论" in lower || "commentary" in lower) tags += "commentary"
    if ("atmos" in lower) tags += "atmos"
    if ("truehd" in lower) tags += "truehd"
    if ("dts" in lower) tags += "dts"
    return tags
}

private fun extractSubtitleTraitTags(label: String?, language: String?): Set<String> {
    val lower = "${label.orEmpty()} ${language.orEmpty()}".lowercase()
    if (lower.isBlank()) return emptySet()
    val tags = mutableSetOf<String>()
    if ("双语" in lower || "中英" in lower || "简英" in lower || "繁英" in lower ||
        "简日" in lower || "繁日" in lower || "bilingual" in lower || "dual" in lower
    ) {
        tags += "bilingual"
    }
    if ("繁" in lower || "正体" in lower || "cht" in lower || "zh-tw" in lower ||
        "zh-hant" in lower || "traditional" in lower || "big5" in lower
    ) {
        tags += "traditional"
    }
    if ("简" in lower || "chs" in lower || "zh-cn" in lower ||
        "zh-hans" in lower || "simplified" in lower
    ) {
        tags += "simplified"
    }
    if ("特效" in lower || "styled" in lower) tags += "styled"
    if ("强制" in lower || "forced" in lower) tags += "forced"
    if ("评论" in lower || "commentary" in lower) tags += "commentary"
    if ("sdh" in lower || "听障" in lower) tags += "sdh"
    return tags
}

/**
 * Resolve the initial audio track to activate on playback start:
 * 1) User's remembered audio preference (exact streamIndex on same source -> exact label -> traits/codec/language)
 * 2) Fallback server preferredAudioLanguage policy.
 */
fun resolveInitialAudioTrackId(
    audioTracks: List<TrackInfo>,
    remembered: RememberedTrackSelection?,
    fallbackLanguage: String?,
): String? {
    if (audioTracks.isEmpty()) return null

    val hasRememberedAudio = remembered != null && (
        remembered.audioTrackIndex != null ||
            !remembered.audioLabel.isNullOrBlank() ||
            !remembered.audioLanguage.isNullOrBlank() ||
            !remembered.audioCodec.isNullOrBlank()
        )

    if (hasRememberedAudio) {
        if (remembered.exactSourceMatch && remembered.audioTrackIndex != null) {
            val byIndex = audioTracks.firstOrNull { it.streamIndex == remembered.audioTrackIndex }
            if (byIndex != null) {
                val targetLang = normalizeTrackLanguage(remembered.audioLanguage)
                val candLang = normalizeTrackLanguage(byIndex.language)
                if (targetLang == null || candLang == null || languagesCompatible(candLang, targetLang)) {
                    return byIndex.id
                }
            }
        }

        val targetLabel = remembered.audioLabel?.trim()?.takeIf { it.isNotEmpty() }
        if (targetLabel != null) {
            audioTracks.firstOrNull { it.label.trim().equals(targetLabel, ignoreCase = true) }?.let {
                return it.id
            }
        }

        val targetTraits = extractAudioTraitTags(remembered.audioLabel)
        val targetCodec = remembered.audioCodec?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val scored = audioTracks.map { track ->
            var score = 0
            if (languagesCompatible(track.language, remembered.audioLanguage)) score += 40
            if (targetTraits.isNotEmpty()) {
                val candTraits = extractAudioTraitTags(track.label)
                score += targetTraits.count { it in candTraits } * 25
                if ("cantonese" in targetTraits && "mandarin" in candTraits && "cantonese" !in candTraits) {
                    score -= 15
                }
                if ("mandarin" in targetTraits && "cantonese" in candTraits && "mandarin" !in candTraits) {
                    score -= 15
                }
            }
            if (targetCodec != null && track.codec?.trim()?.lowercase() == targetCodec) {
                score += 15
            }
            track to score
        }
        val best = scored.maxByOrNull { it.second }
        if (best != null && best.second >= 25) {
            return best.first.id
        }
    }

    val fallback = normalizeTrackLanguage(fallbackLanguage) ?: return null
    val wantChinese = fallback in CHINESE_LANG_ALIASES
    return audioTracks.firstOrNull { track ->
        val lang = normalizeTrackLanguage(track.language)
        if (wantChinese) {
            lang in CHINESE_LANG_ALIASES || "中" in track.label || "国语" in track.label || "简" in track.label
        } else {
            languagesCompatible(lang, fallback)
        }
    }?.id
}

/**
 * Strip Media3 `MergingMediaPeriod`'s leading `"<periodIndex>:"` prefix (e.g. `"1:local-abc"` ->
 * `"local-abc"`, `"2:ext-6"` -> `"ext-6"`) so remembered external/local subtitle IDs match
 * reliably across multi-source Media3 periods.
 */
fun normalizeSubtitleExternalId(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val colonIdx = trimmed.indexOf(':')
    if (colonIdx > 0 && colonIdx < trimmed.lastIndex) {
        val prefix = trimmed.substring(0, colonIdx)
        if (prefix.all { it.isDigit() }) {
            return trimmed.substring(colonIdx + 1).trim().takeIf { it.isNotEmpty() } ?: trimmed
        }
    }
    return trimmed
}

/**
 * Resolve the initial subtitle track (or explicit OFF state) to activate on playback start:
 * 1) Explicit remembered OFF -> always Disable (never auto-re-enable Chinese subtitles).
 * 2) Remembered TRACK -> external ID (MergingMediaPeriod-prefix-safe) -> same-source streamIndex
 *    -> exact/prefix label -> trait/language/codec score.
 * 3) Fallback server preferredSubtitleLanguage policy.
 */
fun resolveInitialSubtitleTrack(
    subtitleTracks: List<TrackInfo>,
    remembered: RememberedTrackSelection?,
    fallbackLanguage: String?,
): SubtitleTrackResolution {
    val mode = remembered?.subtitleMode?.trim()?.lowercase()
    if (mode == "off") {
        return SubtitleTrackResolution.Disable
    }
    if (subtitleTracks.isEmpty()) {
        return SubtitleTrackResolution.KeepDefault
    }

    if (mode == "track") {
        val targetExtId = remembered.subtitleExternalId?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedTargetExtId = normalizeSubtitleExternalId(targetExtId)
        if (remembered.exactSourceMatch && normalizedTargetExtId != null) {
            subtitleTracks.firstOrNull { track ->
                track.formatId == targetExtId ||
                    normalizeSubtitleExternalId(track.formatId).equals(normalizedTargetExtId, ignoreCase = true)
            }?.let {
                return SubtitleTrackResolution.Select(it.id, exactMatch = true)
            }
        }

        if (remembered.exactSourceMatch && remembered.subtitleTrackIndex != null) {
            val byIndex = subtitleTracks.firstOrNull { it.streamIndex == remembered.subtitleTrackIndex }
            if (byIndex != null) {
                val targetLang = normalizeTrackLanguage(remembered.subtitleLanguage)
                val candLang = normalizeTrackLanguage(byIndex.language)
                if (targetLang == null || candLang == null || languagesCompatible(candLang, targetLang)) {
                    return SubtitleTrackResolution.Select(byIndex.id, exactMatch = true)
                }
            }
        }

        val targetLabel = remembered.subtitleLabel?.trim()?.takeIf { it.isNotEmpty() }
        if (targetLabel != null) {
            subtitleTracks.firstOrNull { it.label.trim().equals(targetLabel, ignoreCase = true) }?.let {
                return SubtitleTrackResolution.Select(it.id, exactMatch = true)
            }
            // Match labels decorated by LocalSubtitleStore ("<name> (ASS · 本地)") or buildTrackCatalog ("<name> · ZH · ASS")
            subtitleTracks.firstOrNull { track ->
                val cand = track.label.trim()
                cand.startsWith("$targetLabel (", ignoreCase = true) ||
                    cand.startsWith("$targetLabel ·", ignoreCase = true) ||
                    targetLabel.startsWith("$cand (", ignoreCase = true) ||
                    targetLabel.startsWith("$cand ·", ignoreCase = true)
            }?.let {
                return SubtitleTrackResolution.Select(it.id, exactMatch = true)
            }
        }

        val targetTraits = extractSubtitleTraitTags(remembered.subtitleLabel, remembered.subtitleLanguage)
        val targetCodec = remembered.subtitleCodec?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val scored = subtitleTracks.map { track ->
            var score = 0
            if (languagesCompatible(track.language, remembered.subtitleLanguage)) score += 40
            if (targetTraits.isNotEmpty()) {
                val candTraits = extractSubtitleTraitTags(track.label, track.language)
                score += targetTraits.count { it in candTraits } * 30
                if ("simplified" in targetTraits && "traditional" in candTraits && "simplified" !in candTraits) {
                    score -= 12
                }
                if ("traditional" in targetTraits && "simplified" in candTraits && "traditional" !in candTraits) {
                    score -= 12
                }
            }
            if (targetCodec != null && track.codec?.trim()?.lowercase() == targetCodec) {
                score += 12
            }
            track to score
        }
        val best = scored.maxByOrNull { it.second }
        if (best != null && best.second >= 30) {
            return SubtitleTrackResolution.Select(best.first.id, exactMatch = best.second >= 70)
        }
        return SubtitleTrackResolution.KeepDefault
    }

    val fallback = normalizeTrackLanguage(fallbackLanguage) ?: return SubtitleTrackResolution.KeepDefault
    val wantChinese = fallback in CHINESE_LANG_ALIASES
    val match = subtitleTracks.firstOrNull { track ->
        val lang = normalizeTrackLanguage(track.language)
        val lowerLabel = track.label.lowercase()
        if (wantChinese) {
            lang in CHINESE_LANG_ALIASES || "简" in lowerLabel || "中" in lowerLabel || "chinese" in lowerLabel
        } else {
            languagesCompatible(lang, fallback)
        }
    }
    return if (match != null) {
        SubtitleTrackResolution.Select(match.id, exactMatch = false)
    } else {
        SubtitleTrackResolution.KeepDefault
    }
}

/**
 * Compute uniform scale factor for the libass overlay container when a right-hand floating card
 * overlaps the active video bounds, ensuring bilingual bottom ASS lines NEVER clip off the left
 * edge of AspectRatioFrameLayout and NEVER collide with the right floating card.
 */
fun computeSafeAssAvoidanceScale(
    rootWidthPx: Int,
    videoWidthPx: Int,
    endPaddingPx: Int,
    safeGapPx: Int = 24,
): Float {
    if (endPaddingPx <= 0 || videoWidthPx <= 0) return 1f
    val rightLetterboxPx = ((rootWidthPx - videoWidthPx) / 2).coerceAtLeast(0)
    val overlapInVideoPx = (endPaddingPx - rightLetterboxPx).coerceAtLeast(0)
    if (overlapInVideoPx <= 0) return 1f
    val availableWidth = (videoWidthPx - overlapInVideoPx - safeGapPx).coerceAtLeast(1)
    return (availableWidth.toFloat() / videoWidthPx.toFloat()).coerceIn(0.68f, 1.0f)
}

/**
 * Format raw Media3 codec/MIME strings (e.g. `mp4a.40.2`, `ec-3`, `vnd.dts.hd`) into concise,
 * user-friendly cinema labels without leaking raw technical MIME codes.
 */
fun formatFriendlyAudioCodec(rawCodec: String?, sampleMimeType: String?): String? {
    val probe = listOfNotNull(rawCodec, sampleMimeType)
        .joinToString(" ")
        .trim()
        .lowercase()
    if (probe.isEmpty()) return null
    return when {
        "truehd" in probe || "mlp" in probe -> "TrueHD"
        "ec-3" in probe || "eac3" in probe || "eac-3" in probe -> "EAC3"
        "ac-3" in probe || "ac3" in probe -> "AC3"
        "dts" in probe -> "DTS"
        "mp4a" in probe || "aac" in probe -> "AAC"
        "opus" in probe -> "Opus"
        "flac" in probe -> "FLAC"
        "alac" in probe -> "ALAC"
        "vorbis" in probe -> "Vorbis"
        "mpeg" in probe || "mp3" in probe -> "MP3"
        "pcm" in probe || "raw" in probe -> "PCM"
        else -> rawCodec?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
            ?: sampleMimeType?.substringAfter("/")?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
    }
}
