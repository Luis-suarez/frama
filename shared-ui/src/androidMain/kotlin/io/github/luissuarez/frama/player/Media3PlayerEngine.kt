package io.github.luissuarez.frama.player

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.text.Layout
import android.text.Spanned
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.NoSampleRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.metadata.MetadataOutput
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.MediaSession
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import io.github.luissuarez.frama.domain.PlaybackFailureCategory
import io.github.luissuarez.frama.domain.PlaybackFailureReport
import io.github.luissuarez.frama.domain.ServerAuthContext
import io.github.luissuarez.frama.domain.VideoAspectMode
import io.github.luissuarez.frama.domain.redactSensitiveText
import io.github.luissuarez.frama.platform.EmbyOriginSafeHttp
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.AssHandlerConfig
import io.github.peerless2012.ass.media.kt.withAssMkvSupport
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import io.github.peerless2012.ass.media.widget.AssSubtitleView
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.util.ArrayList
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * V1.0 Android TV Media3 player engine:
 * - Video prefers MediaCodec hardware decoding (4K HDR/DV on TCL 85T7K)
 * - Audio uses EXTENSION_RENDERER_MODE_ON so unsupported DTS/DTS-HD/TrueHD/EAC3 seamlessly
 *   fall back to Jellyfin Media3 FFmpeg audio renderer PCM decoding (never silent)
 * - Uses origin-safe OkHttpDataSource supporting cross-origin/HTTPS->HTTP 302 CDN redirects
 *   without leaking X-Emby-Authorization headers
 * - Owns transport state, 500ms UI progress polling, and track selection locally (zero per-frame FFI)
 */
@OptIn(UnstableApi::class)
class Media3PlayerEngine(
    context: Context,
    private val authProvider: () -> ServerAuthContext?,
    private val frameRateController: AndroidFrameRateController? = null,
    private val followSystemProxy: Boolean = false,
    private val externalMediaSessionManaged: Boolean = false,
    private val isMobileDevice: Boolean = false,
) : PlayerEngine, AndroidSurfaceViewportHost {

    private var mobileAssPivotRatioY: Float = 0.44f

    fun setMobileAssPivotRatioY(ratioY: Float) {
        runOnMain {
            val clamped = ratioY.coerceIn(0.0f, 0.60f)
            if (kotlin.math.abs(mobileAssPivotRatioY - clamped) < 0.005f) return@runOnMain
            mobileAssPivotRatioY = clamped
            boundAssOverlayContainer?.let {
                applyAssTransformInternal(it, currentSubtitleEndAvoidancePx, currentOverlayLift)
            }
        }
    }

    private var onExoPlayerChanged: ((ExoPlayer?) -> Unit)? = null

    fun setExoPlayerListener(listener: ((ExoPlayer?) -> Unit)?) {
        onExoPlayerChanged = listener
        listener?.invoke(player)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    // Immutable per-playback-session HTTP handle and frozen auth snapshot bound directly
    // into each MediaSource so concurrent profile/server switches or release() can NEVER
    // attach a newly active account's credentials to an in-flight request (P1-03).
    private var activeSessionHttpHandle: EmbyOriginSafeHttp.MediaHttpClientHandle? = null
    private val defaultAnonymousHttpHandle: EmbyOriginSafeHttp.MediaHttpClientHandle by lazy {
        EmbyOriginSafeHttp.createSessionMediaClientHandle(boundAuth = null, followSystemProxy = followSystemProxy)
    }
    private var activeBoundAuth: ServerAuthContext? = null

    private val _state = MutableStateFlow(PlayerUiState())
    override val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val _progress = MutableStateFlow(PlayerProgressState())
    override val progress: StateFlow<PlayerProgressState> = _progress.asStateFlow()

    private val _tracks = MutableStateFlow(TrackCatalog())
    override val tracks: StateFlow<TrackCatalog> = _tracks.asStateFlow()

    private val _externalControlEvents = MutableSharedFlow<ExternalPlayerControlEvent>(extraBufferCapacity = 16)
    override val externalControlEvents: Flow<ExternalPlayerControlEvent> = _externalControlEvents.asSharedFlow()

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var mediaSessionSeq: Long = 0L
    private var internalPlayWhenReadyMutationDepth: Int = 0
    private var internalSeekMutationDepth: Int = 0
    private var currentPlan: PlaybackPlan? = null
    private var currentPreset: BufferPreset = BufferPreset.STANDARD_LOW_RAM
    private var currentSubtitleAppearance: SubtitleAppearance = SubtitleAppearance()
    private var currentOverlayLift: Float = 0f
    private var currentSpeed: Float = 1.0f
    private val subtitleOffsetMs = AtomicLong(0L)
    private val audioOffsetMs = AtomicLong(0L)
    private val failureReportSeq = AtomicLong(0L)
    private var assLibassEnabled: Boolean = true
    private var autoFrameRateEnabled: Boolean = false
    private var lastVideoCodecMime: String? = null
    private var lastAudioCodecMime: String? = null
    private var lastVideoHdrFormat: String? = null
    private var activeAssHandler: AssHandler? = null
    private var activeAssSubtitleView: AssSubtitleView? = null
    private var pcmOnlyForSpeed: Boolean = false
    private var isAudioPassthrough: Boolean = false
    private var hasActiveAudioDecoder: Boolean = false
    private var lastRawCues: List<Cue> = emptyList()
    private var cachedStyledBitmapKey: Pair<Bitmap, SubtitleStylePreset>? = null
    private var cachedStyledBitmapValue: Bitmap? = null
    private var boundSurfaceView: SurfaceView? = null
    private var boundSurfaceHolderCallback: SurfaceHolder.Callback? = null
    private var boundAssOverlayContainer: FrameLayout? = null
    private var boundAssLayoutListener: View.OnLayoutChangeListener? = null
    private var boundSubtitleView: SubtitleView? = null
    private var aspectRatioCallback: ((Float) -> Unit)? = null
    private var resizeModeCallback: ((VideoAspectMode) -> Unit)? = null
    private var videoTrackDisabled: Boolean = false
    private var currentAspectMode: VideoAspectMode = VideoAspectMode.FIT
    private var currentSubtitleEndAvoidancePx: Int = 0
    private var preferChineseSubtitleOverride: Boolean? = null
    private var appliedInitialAudioPreference = false
    private var appliedInitialSubtitlePreference = false
    private var subtitleMatchWasExact = false
    private var userOverrodeAudio = false
    private var userOverrodeSubtitle = false
    private val transferredBytesTotal = AtomicLong(0L)
    private val speedEstimator = TransferSpeedEstimator()

    private val streamTransferListener = object : TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onBytesTransferred(
            source: DataSource,
            dataSpec: DataSpec,
            isNetwork: Boolean,
            bytesTransferred: Int,
        ) {
            if (isNetwork && bytesTransferred > 0) {
                transferredBytesTotal.addAndGet(bytesTransferred.toLong())
            }
        }
    }

    private val subtitleResyncRunnable = Runnable {
        val exo = player ?: return@Runnable
        if (currentPlan == null) return@Runnable
        if (exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_BUFFERING) {
            val pos = exo.currentPosition.coerceAtLeast(0L)
            withInternalSeekMutation {
                // Temporarily use EXACT when nudging subtitle offset so video does not jump to a nearby keyframe,
                // then immediately restore CLOSEST_SYNC for fast user seeks (ExoPlayer queues these messages FIFO).
                exo.setSeekParameters(SeekParameters.EXACT)
                exo.seekTo(pos)
                exo.setSeekParameters(SeekParameters.CLOSEST_SYNC)
            }
        }
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            val p = player ?: return
            val duration = p.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                ?: _progress.value.durationMs
                ?: _state.value.durationMs
            val pos = p.currentPosition.coerceAtLeast(0L)
            val buffered = p.bufferedPosition.coerceAtLeast(0L)
            val speedBps = speedEstimator.sample(
                totalBytes = transferredBytesTotal.get(),
                nowMs = SystemClock.elapsedRealtime(),
            )
            // High-frequency 500ms updates emit ONLY to `_progress` so PlayerScreen root never recomposes twice a second.
            _progress.value = PlayerProgressState(
                positionMs = pos,
                durationMs = duration,
                bufferedPositionMs = buffered,
                networkSpeedBytesPerSec = speedBps,
            )
            if (p.playbackState != Player.STATE_ENDED && p.playbackState != Player.STATE_IDLE) {
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = player ?: return
            val isSuppressed = p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
            val transport = resolveTransportStateAfterNativeChange(
                currentTransport = _state.value.transport,
                phase = nativePhase(playbackState),
                playWhenReady = p.playWhenReady,
                isPlaying = p.isPlaying,
                isSuppressed = isSuppressed,
            )
            val duration = p.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                ?: currentPlan?.durationMs
                ?: _progress.value.durationMs
            val pos = p.currentPosition.coerceAtLeast(0L)
            val buffered = p.bufferedPosition.coerceAtLeast(0L)
            val speedBps = speedEstimator.sample(
                totalBytes = transferredBytesTotal.get(),
                nowMs = SystemClock.elapsedRealtime(),
            )
            _progress.value = PlayerProgressState(
                positionMs = pos,
                durationMs = duration,
                bufferedPositionMs = buffered,
                networkSpeedBytesPerSec = speedBps,
            )
            _state.update {
                it.copy(
                    transport = transport,
                    playWhenReady = p.playWhenReady,
                    positionMs = pos,
                    durationMs = duration,
                    bufferedPositionMs = buffered,
                    errorMessage = if (transport == TransportState.ERROR) it.errorMessage else null,
                    recoverableStreamError = if (transport == TransportState.ERROR) it.recoverableStreamError else false,
                )
            }
            if (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING) {
                restartProgressTicker()
            } else {
                mainHandler.removeCallbacks(progressTicker)
            }
            if (shouldForcePausedAssOverlayRefresh(
                    assEnabled = activeAssHandler != null,
                    phase = nativePhase(playbackState),
                    playWhenReady = p.playWhenReady,
                )
            ) {
                schedulePausedAssOverlayRefresh(p)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val p = player ?: return
            val pos = p.currentPosition.coerceAtLeast(0L)
            val isSuppressed = p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
            _progress.update { it.copy(positionMs = pos) }
            _state.update { cur ->
                val nextTransport = resolveTransportStateAfterNativeChange(
                    currentTransport = cur.transport,
                    phase = nativePhase(p.playbackState),
                    playWhenReady = p.playWhenReady,
                    isPlaying = isPlaying,
                    isSuppressed = isSuppressed,
                )
                cur.copy(
                    transport = nextTransport,
                    playWhenReady = p.playWhenReady,
                    positionMs = pos,
                )
            }
            if (isPlaying) {
                restartProgressTicker()
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val p = player ?: return
            val pos = p.currentPosition.coerceAtLeast(0L)
            val isSuppressed = p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
            _state.update { cur ->
                cur.copy(
                    transport = resolveTransportStateAfterNativeChange(
                        currentTransport = cur.transport,
                        phase = nativePhase(p.playbackState),
                        playWhenReady = playWhenReady,
                        isPlaying = p.isPlaying,
                        isSuppressed = isSuppressed,
                    ),
                    playWhenReady = playWhenReady,
                    positionMs = pos,
                )
            }
            if (internalPlayWhenReadyMutationDepth == 0 &&
                currentPlan != null &&
                p.playbackState != Player.STATE_IDLE &&
                (p.playbackState != Player.STATE_ENDED || playWhenReady)
            ) {
                _externalControlEvents.tryEmit(
                    ExternalPlayerControlEvent.PlayPauseChanged(
                        isPaused = !playWhenReady || isSuppressed,
                        positionMs = pos,
                    ),
                )
            }
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            val p = player ?: return
            val pos = p.currentPosition.coerceAtLeast(0L)
            val isSuppressed = playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
            _state.update { cur ->
                cur.copy(
                    transport = resolveTransportStateAfterNativeChange(
                        currentTransport = cur.transport,
                        phase = nativePhase(p.playbackState),
                        playWhenReady = p.playWhenReady,
                        isPlaying = p.isPlaying,
                        isSuppressed = isSuppressed,
                    ),
                    positionMs = pos,
                )
            }
            if (currentPlan != null && p.playbackState == Player.STATE_READY && p.playWhenReady) {
                _externalControlEvents.tryEmit(
                    ExternalPlayerControlEvent.PlayPauseChanged(
                        isPaused = isSuppressed,
                        positionMs = pos,
                    ),
                )
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK || internalSeekMutationDepth > 0 || currentPlan == null) {
                return
            }
            val p = player ?: return
            val targetMs = newPosition.positionMs.coerceAtLeast(0L)
            val isPaused = !p.playWhenReady ||
                p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
            _progress.update { it.copy(positionMs = targetMs) }
            _state.update { it.copy(positionMs = targetMs) }
            _externalControlEvents.tryEmit(
                ExternalPlayerControlEvent.Seeked(
                    positionMs = targetMs,
                    isPaused = isPaused,
                ),
            )
        }

        override fun onTracksChanged(tracks: Tracks) {
            val catalog = buildTrackCatalog(tracks)
            applyPreferredTracksIfNeeded(tracks, catalog)
            val assSelected = activeAssHandler != null &&
                catalog.subtitleTracks.any { it.isSelected && it.isAssSubtitle }
            if (assSelected) {
                lastRawCues = emptyList()
                boundSubtitleView?.setCues(emptyList())
                player?.let { p ->
                    if (shouldForcePausedAssOverlayRefresh(
                            assEnabled = true,
                            phase = nativePhase(p.playbackState),
                            playWhenReady = p.playWhenReady,
                        )
                    ) {
                        schedulePausedAssOverlayRefresh(p)
                    }
                }
            }
            _tracks.value = catalog
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                aspectRatioCallback?.invoke(ratio)
                _state.update { it.copy(videoResolution = "${videoSize.width}×${videoSize.height}") }
                player?.let { p ->
                    if (shouldForcePausedAssOverlayRefresh(
                            assEnabled = activeAssHandler != null,
                            phase = nativePhase(p.playbackState),
                            playWhenReady = p.playWhenReady,
                        )
                    ) {
                        schedulePausedAssOverlayRefresh(p)
                    }
                }
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            lastRawCues = cueGroup.cues
            boundSubtitleView?.setCues(normalizeCuesForUserStyle(cueGroup.cues))
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            _state.update { it.copy(playbackSpeed = playbackParameters.speed) }
        }

        override fun onPlayerError(error: PlaybackException) {
            mainHandler.removeCallbacks(progressTicker)
            val safeDetail = redactSensitiveText(
                error.cause?.localizedMessage
                    ?: error.localizedMessage
                    ?: error.errorCodeName,
            )
            val isRecoverableIo = error.errorCode in setOf(
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            )
            val httpStatus = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            val category = classifyMedia3FailureCategory(
                errorCode = error.errorCode,
                httpStatusCode = httpStatus,
                causeClassName = error.cause?.javaClass?.name,
                causeMessage = error.cause?.message,
            )
            val plan = currentPlan
            val container = plan?.mediaSources
                ?.firstOrNull { it.id == plan.mediaSourceId }
                ?.container
            val report = PlaybackFailureReport(
                reportId = failureReportSeq.incrementAndGet(),
                category = category,
                errorCode = error.errorCodeName,
                videoCodec = lastVideoCodecMime,
                audioCodec = lastAudioCodecMime,
                container = container,
                hdrFormat = lastVideoHdrFormat,
                usedLocalRelay = plan?.let(::planUsesLoopbackRelayOnly) == true,
                assLibassEnabled = assLibassEnabled,
                autoFrameRateEnabled = autoFrameRateEnabled,
            )
            // Always release AFR matching when entering ERROR state so exhausted retries never
            // leave the TV stranded at 24Hz; a successful auto-reconnect re-applies on format change (P2-C).
            frameRateController?.onPlaybackError()
            _state.update {
                it.copy(
                    transport = TransportState.ERROR,
                    errorMessage = "播放失败（${error.errorCodeName}）：$safeDetail",
                    recoverableStreamError = isRecoverableIo,
                    lastFailureReport = report,
                    matchedDisplayRefreshHz = null,
                )
            }
        }
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            _state.update { it.copy(activeVideoDecoder = decoderName) }
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            lastVideoCodecMime = format.sampleMimeType ?: format.codecs
            lastVideoHdrFormat = formatMedia3HdrLabel(format.sampleMimeType, format.colorInfo)
            val validFps = AutoFrameRateMatcher.normalizeSurfaceFrameRateHz(format.frameRate)
            val matchedHz = frameRateController?.onVideoFrameRateDetected(format.frameRate)
            val formatRes = if (format.width > 0 && format.height > 0) {
                val ratio = (format.width.toFloat() * format.pixelWidthHeightRatio.takeIf { it > 0f }.let { it ?: 1f }) /
                    format.height.toFloat()
                if (ratio > 0f) {
                    aspectRatioCallback?.invoke(ratio)
                }
                "${format.width}×${format.height}"
            } else {
                null
            }
            _state.update {
                it.copy(
                    videoResolution = it.videoResolution ?: formatRes,
                    videoFrameRateHz = validFps,
                    matchedDisplayRefreshHz = if (autoFrameRateEnabled) matchedHz else null,
                )
            }
        }

        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long,
        ) {
            val vs = player?.videoSize
            if (vs != null && vs.width > 0 && vs.height > 0) {
                val ratio = (vs.width.toFloat() * vs.pixelWidthHeightRatio) / vs.height.toFloat()
                if (ratio > 0f) {
                    aspectRatioCallback?.invoke(ratio)
                }
                _state.update { it.copy(videoResolution = "${vs.width}×${vs.height}") }
            }
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            hasActiveAudioDecoder = true
            _state.update { it.copy(activeAudioDecoder = decoderName) }
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            lastAudioCodecMime = format.sampleMimeType ?: format.codecs
        }

        override fun onAudioTrackInitialized(
            eventTime: AnalyticsListener.EventTime,
            audioTrackConfig: AudioSink.AudioTrackConfig,
        ) {
            isAudioPassthrough = !Util.isEncodingLinearPcm(audioTrackConfig.encoding)
        }

        override fun onAudioDisabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
            hasActiveAudioDecoder = false
            isAudioPassthrough = false
            _state.update { it.copy(activeAudioDecoder = null) }
        }

        override fun onVideoDisabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
            _state.update { it.copy(activeVideoDecoder = null) }
        }
    }

    override fun attachViews(
        surfaceView: SurfaceView,
        subtitleView: SubtitleView,
        assOverlayContainer: FrameLayout,
        onAspectRatioChanged: (Float) -> Unit,
        onResizeModeChanged: (VideoAspectMode) -> Unit,
    ) {
        runOnMain {
            boundSurfaceView?.let { prev ->
                boundSurfaceHolderCallback?.let { prev.holder.removeCallback(it) }
            }
            boundSurfaceView = surfaceView
            val holderCallback = object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    val matchedHz = frameRateController?.attachSurface(holder.surface)
                    if (autoFrameRateEnabled && matchedHz != null) {
                        _state.update { it.copy(matchedDisplayRefreshHz = matchedHz) }
                    }
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    frameRateController?.detachSurface(holder.surface, surfaceDestroyed = true)
                    _state.update { it.copy(matchedDisplayRefreshHz = null) }
                }
            }
            surfaceView.holder.addCallback(holderCallback)
            boundSurfaceHolderCallback = holderCallback
            boundAssOverlayContainer?.let { prev ->
                boundAssLayoutListener?.let { prev.removeOnLayoutChangeListener(it) }
            }
            boundSubtitleView = subtitleView
            boundAssOverlayContainer = assOverlayContainer
            val assLayoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                    applyAssHorizontalAvoidanceInternal(assOverlayContainer, currentSubtitleEndAvoidancePx)
                    applyAssVerticalLiftInternal(assOverlayContainer, currentOverlayLift)
                }
            }
            assOverlayContainer.addOnLayoutChangeListener(assLayoutListener)
            boundAssLayoutListener = assLayoutListener
            aspectRatioCallback = onAspectRatioChanged
            resizeModeCallback = onResizeModeChanged
            onResizeModeChanged(currentAspectMode)
            applySubtitleHorizontalAvoidanceInternal(subtitleView, currentSubtitleEndAvoidancePx)
            applyAssHorizontalAvoidanceInternal(assOverlayContainer, currentSubtitleEndAvoidancePx)
            applyAssVerticalLiftInternal(assOverlayContainer, currentOverlayLift)
            applySubtitleAppearanceToView(subtitleView, currentSubtitleAppearance)
            frameRateController?.attachSurface(surfaceView.holder.surface)
            player?.setVideoSurfaceView(surfaceView)
            activeAssHandler?.let { handler ->
                if (surfaceView.width > 0 && surfaceView.height > 0) {
                    handler.onSurfaceSizeChanged(surfaceView.width, surfaceView.height)
                }
                attachAssOverlayViewInternal(handler)
            }
            player?.currentCues?.let {
                lastRawCues = it.cues
                subtitleView.setCues(normalizeCuesForUserStyle(it.cues))
            }
        }
    }

    override fun detachViews(surfaceView: SurfaceView) {
        runOnMain {
            if (boundSurfaceView === surfaceView) {
                boundSurfaceHolderCallback?.let { surfaceView.holder.removeCallback(it) }
                boundSurfaceHolderCallback = null
                frameRateController?.detachSurface(surfaceView.holder.surface, surfaceDestroyed = false)
                boundAssOverlayContainer?.let { prev ->
                    boundAssLayoutListener?.let { prev.removeOnLayoutChangeListener(it) }
                }
                boundAssLayoutListener = null
                detachAssOverlayViewInternal()
                player?.clearVideoSurfaceView(surfaceView)
                boundSurfaceView = null
                boundAssOverlayContainer = null
                boundSubtitleView = null
                aspectRatioCallback = null
                resizeModeCallback = null
            }
        }
    }

    fun currentExoPlayer(): ExoPlayer? = player

    override fun currentPositionMs(): Long {
        val live = if (Looper.myLooper() == Looper.getMainLooper()) {
            player?.currentPosition?.coerceAtLeast(0L)
        } else {
            null
        }
        return live ?: _progress.value.positionMs
    }

    override fun load(plan: PlaybackPlan, startPositionMs: Long, autoPlay: Boolean) {
        runOnMain {
            val previousItemId = currentPlan?.itemId
            frameRateController?.onMediaLoadStarted()
            if (shouldResetMediaOffsetsForLoad(previousItemId, plan.itemId)) {
                resetMediaOffsetsInternal()
            } else {
                mainHandler.removeCallbacks(subtitleResyncRunnable)
            }
            // Always recreate AssHandler on a fresh load() so MKV embedded fonts and
            // previously parsed external/embedded ASS track tables never leak across episodes
            // or stale source/subtitle reloads (same-item offsets remain preserved above).
            if (activeAssHandler != null) {
                releasePlayerInternal(clearPlan = false, replacingPlayer = true)
            }
            currentPlan = plan
            val boundAuth = if (planUsesLoopbackRelayOnly(plan)) {
                // All media + subtitle streams traverse the allowlisted Rust loopback relay,
                // so Android OkHttpDataSource stays completely credential-free.
                null
            } else {
                resolveSessionPlaybackAuth(
                    expectedServerId = plan.serverId,
                    sessionAuth = plan.authContext,
                    fallbackProvider = authProvider,
                )
            }
            activeSessionHttpHandle?.close()
            val sessionHandle = EmbyOriginSafeHttp.createSessionMediaClientHandle(
                boundAuth = boundAuth,
                followSystemProxy = followSystemProxy,
            )
            activeSessionHttpHandle = sessionHandle
            activeBoundAuth = boundAuth
            appliedInitialAudioPreference = false
            appliedInitialSubtitlePreference = false
            subtitleMatchWasExact = false
            userOverrodeAudio = false
            userOverrodeSubtitle = false
            isAudioPassthrough = false
            hasActiveAudioDecoder = false
            lastVideoCodecMime = null
            lastAudioCodecMime = null
            lastVideoHdrFormat = null
            lastRawCues = emptyList()
            transferredBytesTotal.set(0L)
            speedEstimator.reset()
            speedEstimator.sample(0L, SystemClock.elapsedRealtime())

            val exo = ensurePlayer()
            val mediaSource = buildSessionMediaSource(plan, sessionHandle)

            // Reset any prior item's track overrides so each newly loaded item cleanly applies
            // its own remembered selection or default language policy.
            val cleanParamsBuilder = exo.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, videoTrackDisabled)
            if (plan.rememberedSelection?.subtitleMode.equals("off", ignoreCase = true)) {
                cleanParamsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                appliedInitialSubtitlePreference = true
                subtitleMatchWasExact = true
            } else {
                cleanParamsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            }
            exo.trackSelectionParameters = cleanParamsBuilder.build()

            _tracks.value = TrackCatalog()
            val clampedStart = startPositionMs.coerceAtLeast(0L)
            val initialDuration = plan.durationMs ?: 0L
            _progress.value = PlayerProgressState(
                positionMs = clampedStart,
                durationMs = initialDuration,
                bufferedPositionMs = 0L,
            )
            _state.update {
                it.copy(
                    transport = TransportState.BUFFERING,
                    playWhenReady = autoPlay,
                    positionMs = clampedStart,
                    durationMs = initialDuration,
                    bufferedPositionMs = 0L,
                    playbackSpeed = currentSpeed,
                    subtitleOffsetMs = subtitleOffsetMs.get(),
                    audioOffsetMs = audioOffsetMs.get(),
                    assLibassEnabled = assLibassEnabled,
                    autoFrameRateEnabled = autoFrameRateEnabled,
                    videoFrameRateHz = null,
                    matchedDisplayRefreshHz = null,
                    errorMessage = null,
                    recoverableStreamError = false,
                    lastFailureReport = null,
                    activeVideoDecoder = null,
                    activeAudioDecoder = null,
                )
            }

            withInternalSeekMutation {
                exo.setMediaSource(mediaSource, clampedStart)
            }
            exo.playbackParameters = PlaybackParameters(currentSpeed, 1.0f)
            exo.prepare()
            withInternalPlayWhenReadyMutation {
                exo.playWhenReady = autoPlay
            }
            restartProgressTicker()
        }
    }

    override fun play() {
        runOnMain {
            _state.update { it.copy(playWhenReady = true) }
            withInternalPlayWhenReadyMutation {
                player?.play()
            }
        }
    }

    override fun pause() {
        runOnMain {
            _state.update { it.copy(playWhenReady = false) }
            withInternalPlayWhenReadyMutation {
                player?.pause()
            }
        }
    }

    override fun seekTo(positionMs: Long) {
        runOnMain {
            val target = positionMs.coerceAtLeast(0L)
            withInternalSeekMutation {
                player?.seekTo(target)
            }
            _progress.update { it.copy(positionMs = target) }
            _state.update { it.copy(positionMs = target) }
        }
    }

    override fun setSpeed(speed: Float) {
        runOnMain {
            val clamped = speed.coerceIn(0.5f, 3.0f)
            currentSpeed = clamped
            _state.update { it.copy(playbackSpeed = clamped) }

            val activePlan = currentPlan
            val mustRebuildPcm = !isMobileDevice &&
                !pcmOnlyForSpeed &&
                activePlan != null &&
                shouldForcePcmForPlaybackSpeed(
                    speed = clamped,
                    isAudioPassthrough = isAudioPassthrough,
                    hasAudioDecoder = hasActiveAudioDecoder,
                )

            if (mustRebuildPcm) {
                // Switch seamlessly from encoded passthrough (AC3/EAC3/DTS) to PCM + Sonic time-stretch
                // at the exact millisecond so speed changes work reliably on TV devices.
                pcmOnlyForSpeed = true
                rebuildPlayerPreservingSessionState(activePlan, targetSpeed = clamped)
            } else {
                player?.playbackParameters = PlaybackParameters(clamped, 1.0f)
            }
        }
    }

    override fun selectAudioTrack(trackId: String) {
        runOnMain {
            val exo = player ?: return@runOnMain
            val parsed = parseTrackId(trackId) ?: return@runOnMain
            val group = exo.currentTracks.groups.getOrNull(parsed.first) ?: return@runOnMain
            if (group.type != C.TRACK_TYPE_AUDIO) return@runOnMain
            userOverrodeAudio = true
            val params = exo.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(parsed.second)))
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .build()
            exo.trackSelectionParameters = params
        }
    }

    override fun selectSubtitleTrack(trackId: String?) {
        runOnMain {
            val exo = player ?: return@runOnMain
            userOverrodeSubtitle = true
            val builder = exo.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)

            if (trackId == null) {
                exo.trackSelectionParameters = builder
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                boundSubtitleView?.setCues(emptyList())
                return@runOnMain
            }

            val parsed = parseTrackId(trackId) ?: return@runOnMain
            val group = exo.currentTracks.groups.getOrNull(parsed.first) ?: return@runOnMain
            if (group.type != C.TRACK_TYPE_TEXT) return@runOnMain
            exo.trackSelectionParameters = builder
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(parsed.second)))
                .build()
        }
    }

    override fun setBufferPreset(preset: BufferPreset) {
        runOnMain {
            if (preset == currentPreset) return@runOnMain
            currentPreset = preset
            _state.update { it.copy(bufferPreset = preset) }

            val activePlan = currentPlan ?: return@runOnMain
            rebuildPlayerPreservingSessionState(activePlan, targetSpeed = currentSpeed)
        }
    }

    override fun applySubtitleAppearance(appearance: SubtitleAppearance) {
        runOnMain {
            val normalized = appearance.copy(
                scale = appearance.scale.coerceIn(0.7f, 1.8f),
                bottomPaddingFraction = appearance.bottomPaddingFraction.coerceIn(0.03f, 0.25f),
            )
            currentSubtitleAppearance = normalized
            _state.update { it.copy(subtitleAppearance = normalized) }
            boundSubtitleView?.let { applySubtitleAppearanceToView(it, normalized) }
        }
    }

    override fun setSubtitleOverlayLift(liftFraction: Float) {
        runOnMain {
            val clamped = liftFraction.coerceIn(0f, 0.54f)
            if (kotlin.math.abs(currentOverlayLift - clamped) < 0.005f) return@runOnMain
            currentOverlayLift = clamped
            boundSubtitleView?.let { view ->
                view.setBottomPaddingFraction(
                    computeMobileSrtSubtitleBottomPadding(
                        currentSubtitleAppearance.bottomPaddingFraction,
                        currentOverlayLift,
                        isMobileDevice = isMobileDevice,
                        fontScale = currentSubtitleFontScale(),
                    ),
                )
                if (lastRawCues.isNotEmpty()) {
                    view.setCues(normalizeCuesForUserStyle(lastRawCues))
                }
                view.requestLayout()
                view.invalidate()
            }
            boundAssOverlayContainer?.let { container ->
                applyAssVerticalLiftInternal(container, clamped)
            }
        }
    }

    override fun setSubtitleOffsetMs(offsetMs: Long) {
        runOnMain {
            val clamped = clampSubtitleOffsetMs(offsetMs)
            if (clamped == subtitleOffsetMs.get()) return@runOnMain
            subtitleOffsetMs.set(clamped)
            _state.update { it.copy(subtitleOffsetMs = clamped) }
            val exo = player
            val ass = activeAssHandler
            if (exo != null && ass != null && currentPlan != null) {
                val mediaPosUs = exo.currentPosition.coerceAtLeast(0L) * 1_000L
                val renderTimeUs = applySubtitleRenderOffsetUs(mediaPosUs, clamped)
                ass.videoTime = renderTimeUs
                if (shouldForcePausedAssOverlayRefresh(
                        assEnabled = true,
                        phase = nativePhase(exo.playbackState),
                        playWhenReady = exo.playWhenReady,
                    )
                ) {
                    ass.videoTimeCallback?.invoke(renderTimeUs)
                    activeAssSubtitleView?.postInvalidate()
                }
            }
            mainHandler.removeCallbacks(subtitleResyncRunnable)
            if (exo != null && currentPlan != null) {
                mainHandler.postDelayed(subtitleResyncRunnable, SUBTITLE_OFFSET_RESYNC_DEBOUNCE_MS)
            }
        }
    }

    override fun setAudioOffsetMs(offsetMs: Long) {
        runOnMain {
            val clamped = clampAudioOffsetMs(offsetMs)
            if (clamped == audioOffsetMs.get()) return@runOnMain
            audioOffsetMs.set(clamped)
            _state.update { it.copy(audioOffsetMs = clamped) }
        }
    }

    override fun setAssLibassEnabled(enabled: Boolean) {
        runOnMain {
            if (enabled == assLibassEnabled) return@runOnMain
            assLibassEnabled = enabled
            _state.update { it.copy(assLibassEnabled = enabled) }

            val activePlan = currentPlan ?: return@runOnMain
            rebuildPlayerPreservingSessionState(activePlan, targetSpeed = currentSpeed)
        }
    }

    /**
     * Unified hot-rebuild path (used by `setAssLibassEnabled`, `setBufferPreset`, and TV passthrough->PCM
     * speed transitions):
     * - Snapshots the active audio/subtitle track (or explicit subtitle OFF) into `plan.rememberedSelection`.
     * - Resets `userOverrodeAudio` / `userOverrodeSubtitle` AFTER releasing the old ExoPlayer so the new
     *   ExoPlayer instance actually re-applies `planForRebuild.rememberedSelection` on `onTracksChanged`.
     * - Pre-disables `C.TRACK_TYPE_TEXT` when `subtitleMode == "off"` so captions never flash back during rebuild.
     */
    private fun rebuildPlayerPreservingSessionState(
        activePlan: PlaybackPlan,
        targetSpeed: Float,
    ) {
        val planForRebuild = snapshotActiveTrackSelectionIntoPlan(activePlan)
        val resumePos = player?.currentPosition?.coerceAtLeast(0L) ?: _state.value.positionMs
        val wasPlaying = shouldAutoPlayOnHotReload(
            playWhenReady = player?.playWhenReady ?: true,
            transport = _state.value.transport,
        )

        releasePlayerInternal(clearPlan = false, replacingPlayer = true)
        currentPlan = planForRebuild
        userOverrodeAudio = false
        userOverrodeSubtitle = false
        appliedInitialAudioPreference = false
        appliedInitialSubtitlePreference = false
        subtitleMatchWasExact = false

        val exo = ensurePlayer()
        val sessionHandle = activeSessionHttpHandle
            ?: EmbyOriginSafeHttp.createSessionMediaClientHandle(
                boundAuth = activeBoundAuth,
                followSystemProxy = followSystemProxy,
            ).also {
                activeSessionHttpHandle = it
            }

        val disableSubtitlesOnRebuild = planForRebuild.rememberedSelection?.subtitleMode
            .equals("off", ignoreCase = true)
        val paramsBuilder = exo.trackSelectionParameters.buildUpon()
        var paramsDirty = false
        if (videoTrackDisabled) {
            paramsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            paramsDirty = true
        }
        if (disableSubtitlesOnRebuild) {
            paramsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            boundSubtitleView?.setCues(emptyList())
            appliedInitialSubtitlePreference = true
            paramsDirty = true
        }
        if (paramsDirty) {
            exo.trackSelectionParameters = paramsBuilder.build()
        }

        withInternalSeekMutation {
            exo.setMediaSource(buildSessionMediaSource(planForRebuild, sessionHandle), resumePos)
        }
        exo.playbackParameters = PlaybackParameters(targetSpeed, 1.0f)
        exo.prepare()
        withInternalPlayWhenReadyMutation {
            exo.playWhenReady = wasPlaying
        }
        restartProgressTicker()
    }

    /**
     * Snapshot the currently active audio & subtitle tracks into `plan.rememberedSelection` BEFORE
     * tearing down & rebuilding ExoPlayer (e.g. toggling `libass` or changing buffer preset), so
     * non-default subtitle/audio tracks remain selected even when subtitle TrackGroup MIME changes.
     */
    private fun snapshotActiveTrackSelectionIntoPlan(plan: PlaybackPlan): PlaybackPlan {
        val catalog = _tracks.value
        val textDisabled = player?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true
        return buildRebuildTrackSnapshotPlan(
            plan = plan,
            catalog = catalog,
            isTextTrackDisabled = textDisabled,
        )
    }

    override fun setAutoFrameRateEnabled(enabled: Boolean) {
        runOnMain {
            if (enabled == autoFrameRateEnabled) return@runOnMain
            autoFrameRateEnabled = enabled
            val strategy = if (enabled) {
                C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
            } else {
                C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
            }
            player?.setVideoChangeFrameRateStrategy(strategy)
            val matchedHz = frameRateController?.setEnabled(enabled)
            _state.update {
                it.copy(
                    autoFrameRateEnabled = enabled,
                    matchedDisplayRefreshHz = if (enabled) matchedHz else null,
                )
            }
        }
    }

    override fun setVideoTrackDisabled(disabled: Boolean) {
        runOnMain {
            if (videoTrackDisabled == disabled) return@runOnMain
            videoTrackDisabled = disabled
            player?.let { exo ->
                exo.trackSelectionParameters = exo.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, disabled)
                    .build()
            }
        }
    }

    override fun setVideoAspectMode(mode: VideoAspectMode) {
        runOnMain {
            if (currentAspectMode == mode) return@runOnMain
            currentAspectMode = mode
            resizeModeCallback?.invoke(mode)
            boundAssOverlayContainer?.let { container ->
                // Re-evaluate geometric ZOOM containment after aspectFrame finishes layout pass,
                // and refresh paused ASS frames so toggling aspect while paused never loses captions.
                container.post {
                    applyAssTransformInternal(container, currentSubtitleEndAvoidancePx, currentOverlayLift)
                }
            }
            player?.let { p ->
                val assSelected = activeAssHandler != null &&
                    _tracks.value.subtitleTracks.any { it.isSelected && it.isAssSubtitle }
                if (shouldForcePausedAssOverlayRefresh(
                        assEnabled = assSelected,
                        phase = nativePhase(p.playbackState),
                        playWhenReady = p.playWhenReady,
                    )
                ) {
                    schedulePausedAssOverlayRefresh(p)
                }
            }
        }
    }

    override fun setSubtitleHorizontalAvoidancePx(endPaddingPx: Int) {
        runOnMain {
            val safePx = endPaddingPx.coerceAtLeast(0)
            if (currentSubtitleEndAvoidancePx == safePx) return@runOnMain
            currentSubtitleEndAvoidancePx = safePx
            boundSubtitleView?.let { applySubtitleHorizontalAvoidanceInternal(it, safePx) }
            boundAssOverlayContainer?.let { applyAssHorizontalAvoidanceInternal(it, safePx) }
        }
    }

    override fun setPreferChineseSubtitle(prefer: Boolean) {
        runOnMain {
            preferChineseSubtitleOverride = prefer
        }
    }

    override fun refreshSubtitleBounds() {
        runOnMain {
            boundSubtitleView?.let { applySubtitleHorizontalAvoidanceInternal(it, currentSubtitleEndAvoidancePx) }
            boundAssOverlayContainer?.let { applyAssHorizontalAvoidanceInternal(it, currentSubtitleEndAvoidancePx) }
        }
    }

    private fun currentSubtitleFontScale(): Float =
        (boundSubtitleView?.context?.resources?.configuration?.fontScale
            ?: appContext.resources.configuration.fontScale)
            .coerceIn(1.0f, 1.35f)

    private fun computeEffectiveSubtitleTextFraction(endPaddingPx: Int): Float {
        val baseFraction = if (isMobileDevice) {
            if (endPaddingPx > 0) 0.045f else 0.052f
        } else {
            if (endPaddingPx > 0) 0.050f else 0.058f
        }
        // SubtitleView.setFractionalTextSize uses FRACTIONAL_IGNORE_PADDING (physical viewport height
        // fraction, ignoring sp fontScale). Apply a restrained fontScale boost on mobile so 1.3x
        // accessibility font enlarges SRT captions legibly without ballooning across 80% of video width.
        val fontScale = currentSubtitleFontScale()
        val fontBoost = if (isMobileDevice) {
            1.0f + (fontScale - 1.0f) * 0.22f
        } else {
            1.0f
        }
        val maxCap = if (isMobileDevice) 0.095f else 0.115f
        return (baseFraction * fontBoost * currentSubtitleAppearance.scale).coerceIn(0.034f, maxCap)
    }

    private fun applySubtitleHorizontalAvoidanceInternal(view: SubtitleView, endPaddingPx: Int) {
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return
        val density = appContext.resources.displayMetrics.density
        val rootView = view.parent as? View
        val aspectView = boundAssOverlayContainer?.parent as? View
        val rootW = rootView?.width ?: 0
        // Keep mobile SRT/VTT/PGS captions strictly inside BOTH the visible 16:9 video frame
        // (aspectFrame left/right bounds) AND physical displayCutout safe insets so captions NEVER
        // bleed into black pillarboxes or collide with front camera cutouts when side cards open.
        val aspectLeftPx = if (isMobileDevice && aspectView != null && aspectView.width > 0 && rootW > 0) {
            aspectView.left.coerceAtLeast(0)
        } else {
            0
        }
        val aspectRightGapPx = if (isMobileDevice && aspectView != null && aspectView.width > 0 && rootW > 0) {
            (rootW - aspectView.right).coerceAtLeast(0)
        } else {
            0
        }
        val cutout = if (isMobileDevice) view.rootWindowInsets?.displayCutout else null
        val leftCutoutPx = cutout?.safeInsetLeft ?: 0
        val rightCutoutPx = cutout?.safeInsetRight ?: 0
        val marginPadPx = if (endPaddingPx > 0) (12f * density).toInt() else (8f * density).toInt()
        val safeStartPx = if (isMobileDevice) {
            maxOf(aspectLeftPx, leftCutoutPx) + marginPadPx
        } else {
            if (endPaddingPx > 0) (16f * density).toInt() else 0
        }
        val safeEndPx = if (isMobileDevice) {
            maxOf(endPaddingPx, maxOf(aspectRightGapPx, rightCutoutPx) + marginPadPx)
        } else {
            endPaddingPx
        }
        var changed = false
        if (lp.marginEnd != safeEndPx) {
            lp.marginEnd = safeEndPx
            changed = true
        }
        if (lp.marginStart != safeStartPx) {
            lp.marginStart = safeStartPx
            changed = true
        }
        view.setFractionalTextSize(computeEffectiveSubtitleTextFraction(endPaddingPx), true)
        if (changed) {
            view.layoutParams = lp
            view.requestLayout()
            view.invalidate()
        }
    }

    private fun applyAssHorizontalAvoidanceInternal(container: FrameLayout, endPaddingPx: Int) {
        applyAssTransformInternal(container, endPaddingPx = endPaddingPx, liftFraction = currentOverlayLift)
    }

    private fun applyAssVerticalLiftInternal(container: FrameLayout, liftFraction: Float) {
        applyAssTransformInternal(container, endPaddingPx = currentSubtitleEndAvoidancePx, liftFraction = liftFraction)
    }

    /**
     * Unified libass canvas geometry transform:
     * - NEVER apply negative `translationY` that pushes top ASS signs / OP lyrics above the video top edge.
     * - Idle full/portrait (`endPaddingPx == 0 && liftFraction <= 0.05f`): untouched 1:1 native ASS coordinates.
     * - Right floating card open (`endPaddingPx > 0`): left-center anchor (`pivotX = 0f, pivotY = 0.5f`)
     *   scales horizontally clear of the 300dp card without dropping top signs.
     * - Controls visible (`endPaddingPx == 0 && liftFraction > 0.05f`):
     *   - `:android-tv` (`!isMobileDevice`): keeps legacy gentle top-anchored shrink (`1 - lift * 0.52`, `pivotY = 0f`)
     *     for 100% zero regression on TV OSD overlays.
     *   - `:android-mobile` (`isMobileDevice`): frames ASS cleanly inside the safe middle window using
     *     `mobileAssPivotRatioY` (0.16H in portrait compact single-row dock; 0.44H in landscape/tablet).
     */
    private fun applyAssTransformInternal(
        container: FrameLayout,
        endPaddingPx: Int,
        liftFraction: Float,
    ) {
        val videoW = container.width
        val videoH = container.height
        container.translationX = 0f
        container.translationY = 0f
        if (videoW <= 0 || videoH <= 0) {
            container.scaleX = 1f
            container.scaleY = 1f
            return
        }
        val aspectParent = container.parent as? View
        val rootParent = aspectParent?.parent as? View
        val rootW = rootParent?.width?.takeIf { it > 0 } ?: videoW
        val rootH = rootParent?.height?.takeIf { it > 0 } ?: videoH
        // When VideoAspectMode.FILL (RESIZE_MODE_ZOOM) expands aspectFrame beyond the screen viewport,
        // keep assOverlayContainer strictly inside aspectFrame (preserving 1:1 SurfaceView parity for
        // ass-media AssRender.setFrameSize) and multiply by geometric containment scale so ASS lines
        // and top signs stay 100% inside visible screen bounds with zero clipping or horizontal drift.
        val zoomContainScale = if (currentAspectMode == VideoAspectMode.FILL) {
            minOf(rootW.toFloat() / videoW.toFloat(), rootH.toFloat() / videoH.toFloat())
                .coerceIn(0.55f, 1.0f)
        } else {
            1.0f
        }
        if (endPaddingPx > 0) {
            val safeGapPx = (14f * appContext.resources.displayMetrics.density).toInt()
            // Under FILL/ZOOM on ultrawide (e.g. 2.39:1 on 16:10 tablet), `videoW > rootW`; pass
            // the visible clamped viewport width so avoidance never clips left or invades the card.
            val effectiveAvoidWidth = if (zoomContainScale < 0.999f) minOf(rootW, videoW) else videoW
            val avoidScale = computeSafeAssAvoidanceScale(
                rootWidthPx = rootW,
                videoWidthPx = effectiveAvoidWidth,
                endPaddingPx = endPaddingPx,
                safeGapPx = safeGapPx,
            )
            val finalScale = (avoidScale * zoomContainScale).coerceIn(0.52f, 1.0f)
            container.pivotX = if (zoomContainScale < 0.999f) videoW * 0.5f else 0f
            container.pivotY = videoH * 0.5f
            if (zoomContainScale < 0.999f) {
                val visibleEndShift = ((endPaddingPx * 0.5f)).coerceAtMost(rootW * 0.25f)
                container.translationX = -visibleEndShift
            }
            container.scaleX = finalScale
            container.scaleY = finalScale
        } else if (liftFraction > 0.05f) {
            if (!isMobileDevice) {
                val scale = ((1f - liftFraction * 0.52f).coerceIn(0.76f, 0.96f) * zoomContainScale)
                    .coerceIn(0.52f, 1.0f)
                container.pivotX = videoW * 0.5f
                container.pivotY = if (zoomContainScale < 0.999f) videoH * 0.5f else 0f
                container.scaleX = scale
                container.scaleY = scale
            } else {
                val scale = ((1f - liftFraction * 1.15f).coerceIn(0.64f, 0.96f) * zoomContainScale)
                    .coerceIn(0.52f, 1.0f)
                container.pivotX = videoW * 0.5f
                container.pivotY = if (zoomContainScale < 0.999f) videoH * 0.5f else videoH * mobileAssPivotRatioY
                container.scaleX = scale
                container.scaleY = scale
            }
        } else {
            container.pivotX = videoW * 0.5f
            container.pivotY = videoH * 0.5f
            container.scaleX = zoomContainScale
            container.scaleY = zoomContainScale
        }
    }

    override fun release() {
        runOnMain {
            // Release ExoPlayer FIRST so no in-flight buffering thread observes cleared session state (P1-03).
            releasePlayerInternal(clearPlan = true)
            frameRateController?.restoreOriginalMode()
            resetMediaOffsetsInternal()
            activeSessionHttpHandle?.close()
            activeSessionHttpHandle = null
            activeBoundAuth = null
            currentSpeed = 1.0f
            videoTrackDisabled = false
            currentAspectMode = VideoAspectMode.FIT
            currentSubtitleEndAvoidancePx = 0
            pcmOnlyForSpeed = false
            isAudioPassthrough = false
            hasActiveAudioDecoder = false
            lastVideoCodecMime = null
            lastAudioCodecMime = null
            lastVideoHdrFormat = null
            currentOverlayLift = 0f
            lastRawCues = emptyList()
            cachedStyledBitmapKey = null
            cachedStyledBitmapValue = null
            transferredBytesTotal.set(0L)
            speedEstimator.reset()
            _tracks.value = TrackCatalog()
            _progress.value = PlayerProgressState()
            _state.update {
                PlayerUiState(
                    transport = TransportState.IDLE,
                    assLibassEnabled = assLibassEnabled,
                    autoFrameRateEnabled = autoFrameRateEnabled,
                    bufferPreset = currentPreset,
                    subtitleAppearance = currentSubtitleAppearance,
                )
            }
        }
    }

    private fun applySubtitleAppearanceToView(view: SubtitleView, appearance: SubtitleAppearance) {
        val style = when (appearance.stylePreset) {
            SubtitleStylePreset.OUTLINE -> CaptionStyleCompat(
                AndroidColor.WHITE,
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                AndroidColor.BLACK,
                null,
            )
            SubtitleStylePreset.SHADOW_BOX -> CaptionStyleCompat(
                AndroidColor.WHITE,
                AndroidColor.argb(204, 10, 10, 14),
                AndroidColor.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                AndroidColor.BLACK,
                null,
            )
            SubtitleStylePreset.YELLOW_OUTLINE -> CaptionStyleCompat(
                AndroidColor.rgb(255, 224, 96),
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                AndroidColor.BLACK,
                null,
            )
        }
        // Force Canvas renderer and disable embedded ASS/SRT styles & font sizes so user preferences always win.
        view.setViewType(SubtitleView.VIEW_TYPE_CANVAS)
        view.setApplyEmbeddedStyles(false)
        view.setApplyEmbeddedFontSizes(false)
        view.setStyle(style)
        view.setFractionalTextSize(computeEffectiveSubtitleTextFraction(currentSubtitleEndAvoidancePx), true)
        view.setBottomPaddingFraction(
            computeMobileSrtSubtitleBottomPadding(
                appearance.bottomPaddingFraction,
                currentOverlayLift,
                isMobileDevice = isMobileDevice,
                fontScale = currentSubtitleFontScale(),
            ),
        )
        if (lastRawCues.isNotEmpty()) {
            view.setCues(normalizeCuesForUserStyle(lastRawCues))
        }
        view.requestLayout()
        view.invalidate()
    }

    /**
     * Normalize cues so user size, color/background style, and vertical position apply reliably:
     * - Text cues (SRT/VTT/ASS/SSA): rebuild as clean centered plain text with unset line/position/size/spans
     *   so ASS absolute coordinates or `<font>` tags never override SubtitleView style or bottom padding.
     * - Bitmap cues (Blu-ray PGS/VobSub): scale bitmap size/height, move bottom anchor line to user height,
     *   and apply lightweight tint/backdrop styling for Shadow Box and Yellow Outline presets.
     */
    private fun normalizeCuesForUserStyle(cues: List<Cue>): List<Cue> {
        if (cues.isEmpty()) return cues
        val effectiveBottom = computeMobileSrtSubtitleBottomPadding(
            currentSubtitleAppearance.bottomPaddingFraction,
            currentOverlayLift,
            isMobileDevice = isMobileDevice,
            fontScale = currentSubtitleFontScale(),
        )
        val scale = currentSubtitleAppearance.scale
        val preset = currentSubtitleAppearance.stylePreset

        return cues.map { cue ->
            val bmp = cue.bitmap
            val rawText = cue.text
            when {
                bmp != null -> {
                    val styledBmp = styleBitmapForUserPreset(bmp, preset)
                    val layout = computeBitmapCueLayout(
                        originalSizeFraction = cue.size.takeIf { it != Cue.DIMEN_UNSET },
                        originalHeightFraction = cue.bitmapHeight.takeIf { it != Cue.DIMEN_UNSET },
                        scale = scale,
                        effectiveBottomPadding = effectiveBottom,
                    )
                    val builder = Cue.Builder()
                        .setBitmap(styledBmp)
                        .setPosition(0.5f)
                        .setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
                        .setLine(layout.bottomLineFraction, Cue.LINE_TYPE_FRACTION)
                        .setLineAnchor(Cue.ANCHOR_TYPE_END)
                        .setSize(layout.sizeFraction)
                    val heightFraction = layout.heightFraction
                    if (heightFraction != null) {
                        builder.setBitmapHeight(heightFraction)
                    } else {
                        builder.setBitmapHeight(Cue.DIMEN_UNSET)
                    }
                    builder.build()
                }

                rawText != null -> {
                    val plain = if (rawText is Spanned) rawText.toString() else rawText.toString()
                    Cue.Builder()
                        .setText(plain)
                        .setTextAlignment(Layout.Alignment.ALIGN_CENTER)
                        .build()
                }

                else -> cue
            }
        }
    }

    private fun styleBitmapForUserPreset(source: Bitmap, preset: SubtitleStylePreset): Bitmap {
        if (preset == SubtitleStylePreset.OUTLINE) return source
        val cacheKey = source to preset
        if (cachedStyledBitmapKey == cacheKey) {
            cachedStyledBitmapValue?.let { if (!it.isRecycled) return it }
        }
        val styled = runCatching {
            val w = source.width.coerceAtLeast(1)
            val h = source.height.coerceAtLeast(1)
            when (preset) {
                SubtitleStylePreset.SHADOW_BOX -> {
                    val padX = (w * 0.04f).toInt().coerceIn(8, 28)
                    val padY = (h * 0.12f).toInt().coerceIn(6, 20)
                    val out = Bitmap.createBitmap(w + padX * 2, h + padY * 2, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(out)
                    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = AndroidColor.argb(196, 10, 10, 14)
                    }
                    val radius = (padY * 1.1f).coerceAtLeast(8f)
                    canvas.drawRoundRect(
                        RectF(0f, 0f, out.width.toFloat(), out.height.toFloat()),
                        radius,
                        radius,
                        bgPaint,
                    )
                    canvas.drawBitmap(source, padX.toFloat(), padY.toFloat(), null)
                    out
                }

                SubtitleStylePreset.YELLOW_OUTLINE -> {
                    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(out)
                    val matrix = ColorMatrix(
                        floatArrayOf(
                            1.00f, 0f, 0f, 0f, 0f,
                            0f, 0.88f, 0f, 0f, 0f,
                            0f, 0f, 0.36f, 0f, 0f,
                            0f, 0f, 0f, 1.00f, 0f,
                        ),
                    )
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        colorFilter = ColorMatrixColorFilter(matrix)
                    }
                    canvas.drawBitmap(source, 0f, 0f, paint)
                    out
                }

                SubtitleStylePreset.OUTLINE -> source
            }
        }.getOrDefault(source)
        cachedStyledBitmapKey = cacheKey
        cachedStyledBitmapValue = styled
        return styled
    }

    private fun resetMediaOffsetsInternal() {
        mainHandler.removeCallbacks(subtitleResyncRunnable)
        subtitleOffsetMs.set(0L)
        audioOffsetMs.set(0L)
        _state.update { it.copy(subtitleOffsetMs = 0L, audioOffsetMs = 0L) }
    }

    private val pausedAssRefreshRunnable = Runnable {
        val exo = player ?: return@Runnable
        val ass = activeAssHandler ?: return@Runnable
        if (!shouldForcePausedAssOverlayRefresh(
                assEnabled = true,
                phase = nativePhase(exo.playbackState),
                playWhenReady = exo.playWhenReady,
            )
        ) {
            return@Runnable
        }
        val mediaPosUs = exo.currentPosition.coerceAtLeast(0L) * 1_000L
        val renderTimeUs = applySubtitleRenderOffsetUs(mediaPosUs, subtitleOffsetMs.get())
        if (ass.videoTime != renderTimeUs) {
            ass.videoTime = renderTimeUs
        }
        ass.videoTimeCallback?.invoke(renderTimeUs)
        activeAssSubtitleView?.postInvalidate()
    }

    private fun schedulePausedAssOverlayRefresh(exo: ExoPlayer) {
        if (player !== exo || activeAssHandler == null) return
        mainHandler.removeCallbacks(pausedAssRefreshRunnable)
        // Post on next main-looper turn so AssHandler's own Player.Listener callbacks finish
        // updating track/surface sizes first, then add a brief follow-up for async subtitle parsing.
        mainHandler.post(pausedAssRefreshRunnable)
        mainHandler.postDelayed(pausedAssRefreshRunnable, PAUSED_ASS_OVERLAY_FOLLOWUP_MS)
    }

    private fun attachAssOverlayViewInternal(handler: AssHandler) {
        val container = boundAssOverlayContainer ?: return
        detachAssOverlayViewInternal()
        val view = AssSubtitleView(container.context, handler).apply {
            isFocusable = false
            isClickable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        container.addView(view)
        activeAssSubtitleView = view
        player?.let { exo ->
            val renderTimeUs = applySubtitleRenderOffsetUs(
                exo.currentPosition.coerceAtLeast(0L) * 1_000L,
                subtitleOffsetMs.get(),
            )
            handler.videoTime = renderTimeUs
            handler.videoTimeCallback?.invoke(renderTimeUs)
            view.postInvalidate()
        }
    }

    private fun detachAssOverlayViewInternal() {
        val view = activeAssSubtitleView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        activeAssSubtitleView = null
    }

    private fun resolveDeviceAssConfig(): AssHandlerConfig {
        val is64Bit = Process.is64Bit()
        val totalRamMb = runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(1_024L)
        }.getOrDefault(3_072L)
        val budget = selectAssRenderBudget(is64BitProcess = is64Bit, totalRamMb = totalRamMb)
        return AssHandlerConfig(
            glyphSize = budget.glyphCacheCount,
            cacheSize = budget.memoryCacheMb,
            maxRenderPixels = budget.maxRenderPixels,
        )
    }

    private fun releasePlayerInternal(clearPlan: Boolean, replacingPlayer: Boolean = false) {
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.removeCallbacks(subtitleResyncRunnable)
        mainHandler.removeCallbacks(pausedAssRefreshRunnable)
        // Strict teardown order: detach AssSubtitleView (stops canvas worker) -> release ExoPlayer
        // (stops AssRenderer callbacks) -> release AssHandler native libass memory.
        detachAssOverlayViewInternal()
        mediaSession?.let { session ->
            runCatching { session.release() }
        }
        mediaSession = null
        player?.let { exo ->
            boundSurfaceView?.let { exo.clearVideoSurfaceView(it) }
            exo.removeListener(playerListener)
            exo.removeAnalyticsListener(analyticsListener)
            exo.release()
        }
        player = null
        if (!replacingPlayer) {
            onExoPlayerChanged?.invoke(null)
        }
        activeAssHandler?.let { handler ->
            runCatching { handler.release() }
        }
        activeAssHandler = null
        boundSubtitleView?.setCues(emptyList())
        if (clearPlan) {
            currentPlan = null
        }
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }

        // On mobile (phone/tablet speakers & headphones), decode multi-channel AC3/EAC3/DTS to PCM
        // via FFmpeg/MediaCodec + Sonic from the start so 0.5x~3.0x speed & hold-2x NEVER trigger an
        // ExoPlayer teardown/rebuild black-frame hiccup. Android TV (`!isMobileDevice`) retains full
        // HDMI bitstream passthrough for AV receivers at 1.0x.
        val forcePcm = pcmOnlyForSpeed || isMobileDevice
        // Prefer platform MediaCodec for 4K HDR/DV video; FFmpeg audio extension kicks in automatically
        // for DTS/TrueHD/EAC3 or when PCM software decoding is required for reliable Sonic speed control.
        val baseRenderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                val builder = DefaultAudioSink.Builder(context)
                    // Always use Media3's SonicAudioProcessor instead of TV firmware AudioTrackPlaybackParams
                    // which silently ignore speed changes on many Android TV boxes/TVs.
                    .setEnableAudioTrackPlaybackParams(false)
                if (forcePcm) {
                    // Disable encoded passthrough (AC3/EAC3/DTS) so Sonic can time-stretch multi-channel PCM.
                    builder.setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                }
                return builder.build()
            }

            override fun buildTextRenderers(
                context: Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>,
            ) {
                val startIdx = out.size
                super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
                for (idx in startIdx until out.size) {
                    out[idx] = OffsettableTextRenderer(out[idx]) { subtitleOffsetMs.get() }
                }
            }

            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>,
            ) {
                val startIdx = out.size
                super.buildAudioRenderers(
                    context,
                    extensionRendererMode,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    audioSink,
                    eventHandler,
                    eventListener,
                    out,
                )
                for (idx in startIdx until out.size) {
                    val renderer = out[idx]
                    if (renderer.mediaClock != null) {
                        out[idx] = OffsetAudioClockRenderer(renderer) { audioOffsetMs.get() }
                    }
                }
            }
        }
            .setExtensionRendererMode(
                if (forcePcm) {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                } else {
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                },
            )
            .setEnableDecoderFallback(true)

        // When libass is enabled, use OVERLAY_CANVAS strictly outside video effects so 4K HDR10 /
        // Dolby Vision hardware MediaCodec output to SurfaceView remains 100% untouched.
        val assHandler = if (assLibassEnabled) {
            runCatching {
                AssHandler(AssRenderType.OVERLAY_CANVAS, resolveDeviceAssConfig())
            }.getOrNull()
        } else {
            null
        }
        val effectiveRenderersFactory: RenderersFactory = if (assHandler != null) {
            OffsettableAssRenderersFactory(assHandler, baseRenderersFactory) { subtitleOffsetMs.get() }
        } else {
            baseRenderersFactory
        }

        // Default factory carries zero auth; every actual playback binds an immutable per-session
        // MediaSource with its frozen auth snapshot via `buildSessionMediaSource`.
        val anonymousFactory = DefaultMediaSourceFactory(
            OkHttpDataSource.Factory(defaultAnonymousHttpHandle.client),
        )
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val hasWakeLockPermission = androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.WAKE_LOCK,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val exo = ExoPlayer.Builder(appContext, effectiveRenderersFactory)
            .setMediaSourceFactory(anonymousFactory)
            .setLoadControl(buildLoadControl(currentPreset))
            .setSeekParameters(SeekParameters.CLOSEST_SYNC)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(if (hasWakeLockPermission) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE)
            .build()
        exo.setVideoChangeFrameRateStrategy(
            if (autoFrameRateEnabled) {
                C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
            } else {
                C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
            },
        )

        exo.addListener(playerListener)
        exo.addAnalyticsListener(analyticsListener)
        player = exo
        onExoPlayerChanged?.invoke(exo)

        if (assHandler != null) {
            // Register AssHandler BEFORE setVideoSurfaceView so it never misses onSurfaceSizeChanged;
            // otherwise AssHandler.updateTrack() passes surfaceSize=(-1,-1) to ass_set_frame_size and renders blank frames.
            assHandler.init(exo)
            activeAssHandler = assHandler
            attachAssOverlayViewInternal(assHandler)
        }
        boundSurfaceView?.let { sv ->
            exo.setVideoSurfaceView(sv)
            if (assHandler != null && sv.width > 0 && sv.height > 0) {
                assHandler.onSurfaceSizeChanged(sv.width, sv.height)
            }
        }

        if (!externalMediaSessionManaged) {
            mediaSessionSeq += 1L
            mediaSession = runCatching {
                MediaSession.Builder(appContext, exo)
                    .setId("frama-tv-playback-$mediaSessionSeq")
                    .build()
            }.getOrNull()
        }
        return exo
    }

    private fun buildSessionMediaSource(
        plan: PlaybackPlan,
        sessionHandle: EmbyOriginSafeHttp.MediaHttpClientHandle,
    ): MediaSource {
        val httpFactory = OkHttpDataSource.Factory(sessionHandle.client)
            .setTransferListener(streamTransferListener)
        val allowedLocalRoots = listOf(
            File(appContext.filesDir, "offline_media"),
            File(appContext.filesDir, "local_subtitles"),
        )
        // Strictly allow ONLY `http`/`https` (via origin-safe OkHttp) and whitelisted private
        // `file://` paths under `filesDir/offline_media/` or `filesDir/local_subtitles/`.
        // Reject arbitrary `file://`, `content://`, `asset://`, or `data://` URIs so neither TV
        // nor Mobile can be tricked by a hostile media server into reading private app files.
        val dataSourceFactory = WhitelistMediaDataSourceFactory(
            httpFactory = httpFactory,
            fileFactory = FileDataSource.Factory().setListener(streamTransferListener),
            allowedLocalRoots = allowedLocalRoots,
        )
        val assHandler = activeAssHandler
        val mediaSourceFactory = if (assHandler != null) {
            val assParserFactory = AssSubtitleParserFactory(assHandler)
            val extractorsFactory = DefaultExtractorsFactory().withAssMkvSupport(assParserFactory, assHandler)
            DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
                .setSubtitleParserFactory(assParserFactory)
        } else {
            DefaultMediaSourceFactory(dataSourceFactory)
        }
        return mediaSourceFactory.createMediaSource(buildMediaItem(plan))
    }

    private fun buildMediaItem(plan: PlaybackPlan): MediaItem {
        val subtitles = plan.externalSubtitles.map { sub ->
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(selectEffectiveSubtitleUrl(sub)))
                .setId(sub.id)
                .setLabel(sub.label)
                .setLanguage(sub.language)
                .setMimeType(sub.mimeType)
                .build()
        }
        val titleParts = plan.title.split(" · ", limit = 2)
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(titleParts.firstOrNull()?.takeIf { it.isNotBlank() } ?: plan.title)
        titleParts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { metaBuilder.setSubtitle(it) }
        plan.posterUrl?.trim()?.takeIf { url ->
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)
        }?.let { safePoster ->
            runCatching { Uri.parse(safePoster) }.getOrNull()?.let { metaBuilder.setArtworkUri(it) }
        }
        val builder = MediaItem.Builder()
            .setMediaId(plan.itemId)
            .setUri(Uri.parse(selectEffectivePlaybackUrl(plan)))
            .setMediaMetadata(metaBuilder.build())
            .setSubtitleConfigurations(subtitles)
        if (isHlsStreamUrl(plan.streamUrl)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        return builder.build()
    }

    private fun probeTotalRamMb(): Long = runCatching {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return@runCatching 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        (info.totalMem / (1024L * 1024L)).coerceAtLeast(0L)
    }.getOrDefault(0L)

    private fun buildLoadControl(preset: BufferPreset): DefaultLoadControl {
        val maxHeapBytes = Runtime.getRuntime().maxMemory()
        val totalRamMb = probeTotalRamMb()
        val targetBufferBytes = resolveAdaptiveTargetBufferBytes(
            preset = preset,
            maxHeapBytes = maxHeapBytes,
            totalRamMb = totalRamMb,
        )
        val durations = resolveBufferProfileDurations(preset)
        val backBufferMs = resolveAdaptiveBackBufferMs(
            preset = preset,
            maxHeapBytes = maxHeapBytes,
            totalRamMb = totalRamMb,
        )
        return DefaultLoadControl.Builder()
            .setTargetBufferBytes(targetBufferBytes)
            .setBufferDurationsMs(
                durations.minBufferMs,
                durations.maxBufferMs,
                durations.bufferForPlaybackMs,
                durations.bufferForPlaybackAfterRebufferMs,
            )
            .setBackBuffer(backBufferMs, true)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
    }

    private fun applyPreferredTracksIfNeeded(tracks: Tracks, catalog: TrackCatalog) {
        val exo = player ?: return
        val plan = currentPlan ?: return
        if (tracks.groups.isEmpty()) return

        val builder = exo.trackSelectionParameters.buildUpon()
        var modified = false

        if (!userOverrodeAudio && !appliedInitialAudioPreference && catalog.audioTracks.isNotEmpty()) {
            appliedInitialAudioPreference = true
            val targetId = resolveInitialAudioTrackId(
                audioTracks = catalog.audioTracks,
                remembered = plan.rememberedSelection,
                fallbackLanguage = plan.preferredAudioLanguage,
            )
            val parsed = targetId?.let(::parseTrackId)
            val targetTrack = catalog.audioTracks.firstOrNull { it.id == targetId }
            if (parsed != null && targetTrack?.isSelected != true) {
                val group = tracks.groups.getOrNull(parsed.first)
                if (group != null && group.type == C.TRACK_TYPE_AUDIO) {
                    builder
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(parsed.second)))
                    modified = true
                }
            }
        }

        if (!userOverrodeSubtitle) {
            val modeOff = plan.rememberedSelection?.subtitleMode.equals("off", ignoreCase = true)
            if (modeOff) {
                if (!appliedInitialSubtitlePreference) {
                    appliedInitialSubtitlePreference = true
                    subtitleMatchWasExact = true
                    builder
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    boundSubtitleView?.setCues(emptyList())
                    modified = true
                }
            } else if (catalog.subtitleTracks.isNotEmpty() && (!appliedInitialSubtitlePreference || !subtitleMatchWasExact)) {
                // When user explicitly enabled "优先匹配简体中文/双语字幕" on mobile, prefer Chinese ahead of
                // non-Chinese server defaults (e.g. `eng`), while still respecting explicit per-item rememberedSelection.
                val effectiveFallbackLanguage = when (preferChineseSubtitleOverride) {
                    true -> "chi"
                    false -> null
                    null -> plan.preferredSubtitleLanguage
                }
                when (
                    val res = resolveInitialSubtitleTrack(
                        subtitleTracks = catalog.subtitleTracks,
                        remembered = plan.rememberedSelection,
                        fallbackLanguage = effectiveFallbackLanguage,
                    )
                ) {
                    SubtitleTrackResolution.Disable -> {
                        appliedInitialSubtitlePreference = true
                        subtitleMatchWasExact = true
                        builder
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        boundSubtitleView?.setCues(emptyList())
                        modified = true
                    }

                    is SubtitleTrackResolution.Select -> {
                        val shouldApply = !appliedInitialSubtitlePreference || (res.exactMatch && !subtitleMatchWasExact)
                        appliedInitialSubtitlePreference = true
                        if (res.exactMatch) subtitleMatchWasExact = true
                        val parsed = parseTrackId(res.trackId)
                        val targetTrack = catalog.subtitleTracks.firstOrNull { it.id == res.trackId }
                        if (shouldApply && parsed != null && targetTrack?.isSelected != true) {
                            val group = tracks.groups.getOrNull(parsed.first)
                            if (group != null && group.type == C.TRACK_TYPE_TEXT) {
                                builder
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                    .addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(parsed.second)))
                                modified = true
                            }
                        }
                    }

                    SubtitleTrackResolution.KeepDefault -> {
                        appliedInitialSubtitlePreference = true
                    }
                }
            }
        }

        if (modified) {
            exo.trackSelectionParameters = builder.build()
        }
    }

    private fun buildTrackCatalog(tracks: Tracks): TrackCatalog {
        val audio = mutableListOf<TrackInfo>()
        val subs = mutableListOf<TrackInfo>()

        tracks.groups.forEachIndexed { gIdx, group ->
            when (group.type) {
                C.TRACK_TYPE_AUDIO -> {
                    for (tIdx in 0 until group.length) {
                        if (!group.isTrackSupported(tIdx)) continue
                        val fmt = group.getTrackFormat(tIdx)
                        val friendlyCodec = formatFriendlyAudioCodec(fmt.codecs, fmt.sampleMimeType)
                        val ch = fmt.channelCount.takeIf { it > 0 }?.let { count ->
                            when (count) {
                                1 -> "1.0"
                                2 -> "2.0"
                                6 -> "5.1"
                                8 -> "7.1"
                                else -> "${count}ch"
                            }
                        }
                        val rawLabel = fmt.label?.trim()?.takeIf { it.isNotEmpty() }
                        val lowerLabel = rawLabel?.lowercase(Locale.ROOT).orEmpty()
                        val langToken = fmt.language?.trim()?.uppercase(Locale.ROOT)
                            ?.takeIf { it.isNotEmpty() && it != "UND" }
                            ?.takeUnless { token ->
                                val low = token.lowercase(Locale.ROOT)
                                low in lowerLabel ||
                                    (low in setOf("zh", "zho", "chi") && ("中" in lowerLabel || "国语" in lowerLabel || "粤语" in lowerLabel)) ||
                                    (low in setOf("en", "eng") && ("英" in lowerLabel || "english" in lowerLabel))
                            }
                        val codecToken = friendlyCodec?.takeUnless { it.lowercase(Locale.ROOT) in lowerLabel }
                        val chToken = ch?.takeUnless { it in lowerLabel }
                        val parts = listOfNotNull(rawLabel, langToken, codecToken, chToken).distinct()
                        val idx = audio.size
                        audio += TrackInfo(
                            id = "$gIdx:$tIdx",
                            label = if (parts.isEmpty()) "音轨 ${idx + 1}" else parts.joinToString(" · "),
                            language = fmt.language,
                            codec = friendlyCodec,
                            isSelected = group.isTrackSelected(tIdx),
                            streamIndex = idx,
                            formatId = fmt.id,
                        )
                    }
                }

                C.TRACK_TYPE_TEXT -> {
                    for (tIdx in 0 until group.length) {
                        if (!group.isTrackSupported(tIdx)) continue
                        val fmt = group.getTrackFormat(tIdx)
                        val mime = fmt.sampleMimeType.orEmpty().lowercase(Locale.ROOT)
                        val codecsLower = fmt.codecs.orEmpty().lowercase(Locale.ROOT)
                        val isBitmap = mime.contains("pgs") || mime.contains("vobsub") || mime.contains("dvbsubs")
                        val isAss = isAssSubtitleFormat(fmt.sampleMimeType, fmt.codecs)
                        val rawCodec = fmt.sampleMimeType?.substringAfter("/")
                        val displayCodec = when {
                            isAss -> "ASS"
                            rawCodec != null && !rawCodec.equals("x-media3-cues", ignoreCase = true) ->
                                rawCodec.uppercase(Locale.ROOT)
                            codecsLower.contains("subrip") -> "SRT"
                            codecsLower.contains("vtt") -> "VTT"
                            else -> null
                        }
                        val rawLabel = fmt.label?.trim()?.takeIf { it.isNotEmpty() }
                        val lowerLabel = rawLabel?.lowercase(Locale.ROOT).orEmpty()
                        val langToken = fmt.language?.trim()?.uppercase(Locale.ROOT)
                            ?.takeIf { it.isNotEmpty() && it != "UND" }
                            ?.takeUnless { token ->
                                val low = token.lowercase(Locale.ROOT)
                                low in lowerLabel ||
                                    (low in setOf("zh", "zho", "chi") && ("中" in lowerLabel || "简" in lowerLabel || "繁" in lowerLabel || "双语" in lowerLabel)) ||
                                    (low in setOf("en", "eng") && ("英" in lowerLabel || "english" in lowerLabel)) ||
                                    (low in setOf("ja", "jpn") && ("日" in lowerLabel || "japanese" in lowerLabel))
                            }
                        val codecToken = displayCodec?.takeUnless { token ->
                            val low = token.lowercase(Locale.ROOT)
                            low in lowerLabel || (low == "ass" && "ssa" in lowerLabel)
                        }
                        val parts = listOfNotNull(rawLabel, langToken, codecToken).distinct()
                        val idx = subs.size
                        subs += TrackInfo(
                            id = "$gIdx:$tIdx",
                            label = if (parts.isEmpty()) "字幕 ${idx + 1}" else parts.joinToString(" · "),
                            language = fmt.language,
                            codec = displayCodec,
                            isSelected = group.isTrackSelected(tIdx),
                            isBitmapSubtitle = isBitmap,
                            isAssSubtitle = isAss,
                            streamIndex = idx,
                            formatId = fmt.id,
                        )
                    }
                }
            }
        }
        return TrackCatalog(audioTracks = audio, subtitleTracks = subs)
    }

    private fun parseTrackId(trackId: String): Pair<Int, Int>? {
        val parts = trackId.split(":")
        if (parts.size != 2) return null
        val g = parts[0].toIntOrNull() ?: return null
        val t = parts[1].toIntOrNull() ?: return null
        return g to t
    }

    private fun nativePhase(playbackState: Int): NativePlaybackPhase = when (playbackState) {
        Player.STATE_BUFFERING -> NativePlaybackPhase.BUFFERING
        Player.STATE_READY -> NativePlaybackPhase.READY
        Player.STATE_ENDED -> NativePlaybackPhase.ENDED
        else -> NativePlaybackPhase.IDLE
    }

    private inline fun withInternalPlayWhenReadyMutation(block: () -> Unit) {
        internalPlayWhenReadyMutationDepth += 1
        try {
            block()
        } finally {
            internalPlayWhenReadyMutationDepth -= 1
        }
    }

    private inline fun withInternalSeekMutation(block: () -> Unit) {
        internalSeekMutationDepth += 1
        try {
            block()
        } finally {
            internalSeekMutationDepth -= 1
        }
    }

    private fun restartProgressTicker() {
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.postDelayed(progressTicker, 500L)
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private class OffsettableTextRenderer(
        delegate: Renderer,
        private val offsetMsProvider: () -> Long,
    ) : ForwardingRenderer(delegate) {
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            super.render(
                applySubtitleRenderOffsetUs(positionUs, offsetMsProvider()),
                elapsedRealtimeUs,
            )
        }

        override fun resetPosition(positionUs: Long) {
            super.resetPosition(
                applySubtitleRenderOffsetUs(positionUs, offsetMsProvider()),
            )
        }
    }

    private class OffsetAudioClockRenderer(
        delegate: Renderer,
        private val offsetMsProvider: () -> Long,
    ) : ForwardingRenderer(delegate) {
        private var cachedDelegateClock: MediaClock? = null
        private var cachedWrappedClock: MediaClock? = null

        override fun getMediaClock(): MediaClock? {
            val delegateClock = super.getMediaClock() ?: return null
            if (cachedDelegateClock !== delegateClock || cachedWrappedClock == null) {
                cachedDelegateClock = delegateClock
                cachedWrappedClock = OffsetMediaClock(delegateClock, offsetMsProvider)
            }
            return cachedWrappedClock
        }
    }

    private class OffsetMediaClock(
        private val delegate: MediaClock,
        private val offsetMsProvider: () -> Long,
    ) : MediaClock {
        override fun getPositionUs(): Long =
            applyAudioClockOffsetUs(delegate.positionUs, offsetMsProvider())

        override fun hasSkippedSilenceSinceLastCall(): Boolean =
            delegate.hasSkippedSilenceSinceLastCall()

        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            delegate.playbackParameters = playbackParameters
        }

        override fun getPlaybackParameters(): PlaybackParameters =
            delegate.playbackParameters
    }

    private class OffsettableAssRenderersFactory(
        private val assHandler: AssHandler,
        private val delegate: RenderersFactory,
        private val offsetMsProvider: () -> Long,
    ) : RenderersFactory {
        override fun createRenderers(
            eventHandler: Handler,
            videoRendererEventListener: VideoRendererEventListener,
            audioRendererEventListener: AudioRendererEventListener,
            textRendererOutput: TextOutput,
            metadataRendererOutput: MetadataOutput,
        ): Array<Renderer> {
            val base = delegate.createRenderers(
                eventHandler,
                videoRendererEventListener,
                audioRendererEventListener,
                textRendererOutput,
                metadataRendererOutput,
            )
            return base + OffsettableAssRenderer(assHandler, offsetMsProvider)
        }
    }

    private class OffsettableAssRenderer(
        private val assHandler: AssHandler,
        private val offsetMsProvider: () -> Long,
    ) : NoSampleRenderer() {
        private var currentStreamOffsetUs: Long = INITIAL_RENDERER_POSITION_OFFSET_US

        override fun getName(): String = "FramaOffsettableAssRenderer"

        override fun onRendererOffsetChanged(offsetUs: Long) {
            currentStreamOffsetUs = offsetUs
        }

        override fun onReset() {
            currentStreamOffsetUs = INITIAL_RENDERER_POSITION_OFFSET_US
        }

        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            val mediaPosUs = (positionUs - currentStreamOffsetUs).coerceAtLeast(0L)
            assHandler.videoTime = applySubtitleRenderOffsetUs(mediaPosUs, offsetMsProvider())
        }
    }

    private companion object {
        const val SUBTITLE_OFFSET_RESYNC_DEBOUNCE_MS = 350L
        const val PAUSED_ASS_OVERLAY_FOLLOWUP_MS = 180L
        const val INITIAL_RENDERER_POSITION_OFFSET_US = 1_000_000_000_000L
    }
}

private val ALLOWED_LOCAL_MEDIA_EXTENSIONS: Set<String> = setOf(
    "media",
    "mkv",
    "mp4",
    "m4v",
    "mov",
    "ts",
    "m2ts",
    "webm",
    "avi",
    "flv",
    "ass",
    "ssa",
    "srt",
    "vtt",
    "sub",
    "sup",
)

internal fun isAllowedWhitelistedLocalFilePath(
    scheme: String?,
    rawPath: String?,
    allowedRoots: List<File>,
): Boolean {
    if (!scheme.equals("file", ignoreCase = true)) return false
    val path = rawPath?.takeIf { it.isNotBlank() } ?: return false
    val targetCanonical = runCatching { File(path).canonicalPath }.getOrNull() ?: return false
    val targetFile = File(targetCanonical)
    val ext = targetFile.extension.lowercase(Locale.ROOT)
    if (ext !in ALLOWED_LOCAL_MEDIA_EXTENSIONS) {
        return false
    }
    val insideAllowed = allowedRoots.any { root ->
        val rootCanonical = runCatching { root.canonicalPath }.getOrNull() ?: return@any false
        targetCanonical.startsWith(rootCanonical + File.separator)
    }
    return insideAllowed && targetFile.isFile
}

@OptIn(UnstableApi::class)
internal fun isAllowedWhitelistedLocalFileUri(uri: Uri, allowedRoots: List<File>): Boolean =
    isAllowedWhitelistedLocalFilePath(uri.scheme, uri.path, allowedRoots)

@OptIn(UnstableApi::class)
private class WhitelistMediaDataSourceFactory(
    private val httpFactory: DataSource.Factory,
    private val fileFactory: DataSource.Factory,
    private val allowedLocalRoots: List<File>,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = WhitelistMediaDataSource(
        httpDataSource = httpFactory.createDataSource(),
        fileDataSource = fileFactory.createDataSource(),
        allowedLocalRoots = allowedLocalRoots,
    )
}

@OptIn(UnstableApi::class)
private class WhitelistMediaDataSource(
    private val httpDataSource: DataSource,
    private val fileDataSource: DataSource,
    private val allowedLocalRoots: List<File>,
) : DataSource {
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        httpDataSource.addTransferListener(transferListener)
        fileDataSource.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val chosen = when (scheme) {
            "http", "https" -> httpDataSource
            "file" -> {
                if (!isAllowedWhitelistedLocalFileUri(uri, allowedLocalRoots)) {
                    throw IOException("Blocked non-whitelisted local file URI in playback engine")
                }
                fileDataSource
            }
            else -> throw IOException("Unsupported playback URI scheme: $scheme")
        }
        active = chosen
        return chosen.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        active?.responseHeaders ?: emptyMap()

    override fun close() {
        val current = active
        active = null
        current?.close()
    }
}

@OptIn(UnstableApi::class)
internal fun classifyMedia3FailureCategory(
    errorCode: Int,
    httpStatusCode: Int? = null,
    causeClassName: String? = null,
    causeMessage: String? = null,
): PlaybackFailureCategory = when (errorCode) {
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
    -> PlaybackFailureCategory.DECODER_UNSUPPORTED

    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
    -> PlaybackFailureCategory.AUDIO_SINK

    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    -> PlaybackFailureCategory.CONTAINER_DEMUX

    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
        if (httpStatusCode in setOf(401, 403, 410)) {
            PlaybackFailureCategory.LINK_EXPIRED
        } else {
            PlaybackFailureCategory.NETWORK_HTTP
        }
    }

    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
    PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
    PlaybackException.ERROR_CODE_TIMEOUT,
    -> PlaybackFailureCategory.NETWORK_HTTP

    else -> {
        val hint = "${causeClassName.orEmpty()} ${causeMessage.orEmpty()}".lowercase()
        if (hint.contains("subtitle") || hint.contains("libass") || hint.contains("textrenderer")) {
            PlaybackFailureCategory.SUBTITLE_RENDER
        } else {
            PlaybackFailureCategory.UNKNOWN
        }
    }
}

@OptIn(UnstableApi::class)
internal fun formatMedia3HdrLabel(
    sampleMimeType: String?,
    colorInfo: ColorInfo?,
): String? {
    if (sampleMimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) {
        return "DolbyVision"
    }
    return when (colorInfo?.colorTransfer) {
        C.COLOR_TRANSFER_ST2084 -> "HDR10"
        C.COLOR_TRANSFER_HLG -> "HLG"
        else -> null
    }
}

/**
 * Pure snapshot helper for hot ExoPlayer rebuilds (`setAssLibassEnabled`, `setBufferPreset`,
 * TV passthrough->PCM speed transitions). Captures currently selected non-default audio/subtitle
 * tracks or explicit subtitle OFF into `plan.rememberedSelection` with normalized external IDs.
 */
internal fun buildRebuildTrackSnapshotPlan(
    plan: PlaybackPlan,
    catalog: TrackCatalog,
    isTextTrackDisabled: Boolean,
): PlaybackPlan {
    val selAudio = catalog.audioTracks.firstOrNull { it.isSelected }
    val selSub = catalog.subtitleTracks.firstOrNull { it.isSelected }
    val subExplicitlyDisabled = isTextTrackDisabled ||
        (catalog.subtitleTracks.isNotEmpty() && selSub == null)
    val prev = plan.rememberedSelection
    val merged = io.github.luissuarez.frama.domain.RememberedTrackSelection(
        exactSourceMatch = true,
        audioLanguage = selAudio?.language ?: prev?.audioLanguage,
        audioLabel = selAudio?.label ?: prev?.audioLabel,
        audioCodec = selAudio?.codec ?: prev?.audioCodec,
        audioTrackIndex = selAudio?.streamIndex ?: prev?.audioTrackIndex,
        subtitleMode = when {
            subExplicitlyDisabled -> "off"
            selSub != null -> "track"
            else -> prev?.subtitleMode
        },
        subtitleLanguage = selSub?.language ?: if (subExplicitlyDisabled) null else prev?.subtitleLanguage,
        subtitleLabel = selSub?.label ?: if (subExplicitlyDisabled) null else prev?.subtitleLabel,
        subtitleCodec = selSub?.codec ?: if (subExplicitlyDisabled) null else prev?.subtitleCodec,
        subtitleTrackIndex = selSub?.streamIndex ?: if (subExplicitlyDisabled) null else prev?.subtitleTrackIndex,
        subtitleExternalId = normalizeSubtitleExternalId(selSub?.formatId)
            ?: if (subExplicitlyDisabled) null else normalizeSubtitleExternalId(prev?.subtitleExternalId),
    )
    return plan.copy(rememberedSelection = merged)
}
