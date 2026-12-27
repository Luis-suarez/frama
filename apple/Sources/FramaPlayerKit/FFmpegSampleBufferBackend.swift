#if os(iOS)
import AVFoundation
import AVKit
import CoreGraphics
import CoreMedia
import CoreVideo
import Foundation
import FramaCoreKit
import FramaFFmpegDynamic
import VideoToolbox

// MARK: - Pure LGPL-2.1 FFmpeg + Apple Native AVSampleBufferDisplayLayer / AVSampleBufferAudioRenderer Engine

/// Production iOS / iPadOS hardware playback backend:
/// - **Compliance**: Dynamically links `FramaFFmpegDynamic.framework` (pure LGPL-2.1, ZERO GPL, ZERO LGPL-3.0,
///   ZERO third-party TLS/crypto libraries — all external HTTPS/auth/302 traffic flows over `http://127.0.0.1`
///   via Rust Core `frama-proxy`. Note: static `EmbyCoreFFI` uses open-source `rustls`/`XChaCha20-Poly1305`,
///   so App Store submission requires the one-time BIS/NSA EAR §742.15(b) TSU notification before declaring
///   `ITSAppUsesNonExemptEncryption = false`; see `docs/specs/apple-native-spec.md`).
/// - **Architecture (Decoupled Producer-Consumer)**:
///   1. Dedicated `demuxQueue` asynchronously prefetches container `AVPacket`s into a bounded memory queue
///      (up to 48 MiB / 12s ahead) to absorb high-bitrate 4K network/proxy jitter without stalling playback.
///   2. Dedicated `decodeQueue` decodes & enqueues samples strictly honoring `isReadyForMoreMediaData`
///      backpressure on both `AVSampleBufferDisplayLayer` and `AVSampleBufferAudioRenderer`, paired with
///      automatic rebuffering (pausing clock on underrun, resuming cleanly once buffer recovers).
/// - **Video (Zero-Stutter + Zero-Black-Screen)**:
///   - Default path: `libavcodec` + Apple `AV_HWDEVICE_TYPE_VIDEOTOOLBOX` (`thread_count = 1`) producing
///     presentation-ordered zero-copy `CVPixelBuffer`s (`NV12` / 10-bit `P010` HDR10/HLG) with complete
///     `BT.2020` / `PQ` / `HLG` / `MDCV` / `CLLI` / `SAR` attachments — eliminates MKV missing/out-of-order
///     B-pyramid DTS stutter completely.
///   - Dolby Vision Profile 5/8: Compressed `dvh1` passthrough with monotonic DTS synthesis AND automatic
///     circuit-breaker fallback to `libavcodec` HDR10 base-layer decoding if `displayLayer.status == .failed`.
///   - Unsupported hardware profiles (H.264 High 10-bit, 4:0:0 Monochrome/Gray, 4:2:2/4:4:4, interlaced,
///     VC-1, MPEG-2, MPEG-4, VP8) or runtime VT failure: automatic multi-threaded CPU decode with fast
///     direct `NV12` / `P010` / `Gray8->NV12` (and BGRA fallback) `CVPixelBuffer` conversion — zero black screens.
/// - **Audio & Subtitles**: Full-format `libavcodec` + `libswresample` (AAC/AC3/EAC3/DTS/TrueHD/FLAC/Opus)
///   with reusable scratch buffers; native embedded text (ASS/SSA/SRT/WebVTT) & Blu-ray PGS/VobSub bitmap cues.
/// - **PiP**: Native `AVPictureInPictureController` via `AVPictureInPictureSampleBufferPlaybackDelegate`.
@MainActor
internal final class FFmpegSampleBufferBackend: NSObject {
    internal struct OpenedMetadata: Sendable {
        let durationSec: Double
        let audioTracks: [FramaPlayerTrack]
        let subtitleTracks: [FramaPlayerTrack]
        let chapters: [FramaChapterMarker]
        let defaultAudioTrackID: Int?
        let defaultSubtitleTrackID: Int?
        let videoCodec: String
        let audioCodec: String
        let hardwareDecoder: String
        let pixelFormat: String
        let colorPrimaries: String
        let transferGamma: String
        let videoWidth: Int
        let videoHeight: Int
        let containerFPS: Double
        let videoBitrateMbps: Double
    }

    internal struct TextSubtitleCue: Sendable {
        let startSec: Double
        let endSec: Double
        let text: String
    }

    internal struct BitmapSubtitleEntry {
        let id: UInt64
        let startSec: Double
        var endSec: Double
        let cgImage: CGImage
        let normalizedRect: CGRect
        var isOpenEnded: Bool = false
    }

    // MARK: - Persistent Apple Rendering Primitives

    internal let displayLayer: AVSampleBufferDisplayLayer
    internal let audioRenderer = AVSampleBufferAudioRenderer()
    internal let synchronizer = AVSampleBufferRenderSynchronizer()

    // MARK: - Engine Callbacks (MainActor)

    internal var onMetadataReady: (@MainActor (OpenedMetadata) -> Void)?
    internal var onHardwareDecoderChanged: (@MainActor (String) -> Void)?
    internal var onStateChanged: (@MainActor (FramaPlaybackState) -> Void)?
    internal var onProgressTick: (@MainActor (_ currentSec: Double, _ bufferedSec: Double, _ droppedFrames: Int64) -> Void)?
    internal var onEmbeddedTextSubtitleChanged: (@MainActor (String) -> Void)?
    internal var onEmbeddedBitmapSubtitleChanged: (@MainActor (FramaSubtitleBitmapCue?) -> Void)?
    internal var onPlaybackEnded: (@MainActor () -> Void)?
    internal var onPiPControlRequest: (@MainActor (_ action: PiPControlAction) -> Void)?
    internal var onHandleDelta: ((Int) -> Void)?

    internal enum PiPControlAction {
        case setPlaying(Bool)
        case skipBy(Double)
    }

    // MARK: - MainActor Synchronized Shadow State (read safely by PiP delegate & UI)

    private(set) var durationSec: Double = 0
    private(set) var currentTimeSec: Double = 0
    private(set) var isPlayingDesired: Bool = false
    private(set) var playbackSpeed: Double = 1.0
    private(set) var isMuted: Bool = false
    private(set) var audioDelaySec: Double = 0.0
    private(set) var subtitleDelaySec: Double = 0.0
    private(set) var isAudioOnlyBackground: Bool = false
    private(set) var selectedAudioTrackID: Int?
    private(set) var selectedEmbeddedSubtitleTrackID: Int? // nil or 0 = disabled / external

    internal weak var pipControllerForInvalidation: NativePictureInPictureController?

    /// Exposes real decoded/enqueued video frame count for automated tests (zero black-screen verification).
    internal var decodedVideoFrameCountForTesting: Int64 {
        activeSession?.readClockSnapshot().enqueuedVideoFrames ?? 0
    }

    private let isHeadless: Bool
    private let demuxQueue = DispatchQueue(
        label: "io.github.luissuarez.frama.ffmpeg.demux",
        qos: .userInitiated
    )
    private let decodeQueue = DispatchQueue(
        label: "io.github.luissuarez.frama.ffmpeg.decode",
        qos: .userInteractive
    )
    private var uiTimer: Timer?
    private var pausedTickSkipCounter: Int = 0
    private var activeSession: WorkerSession?
    private let deinitLock = NSLock()
    private nonisolated(unsafe) var activeSessionForDeinit: WorkerSession?
    private var sessionGeneration: UInt64 = 0
    private var hasEnteredTerminalFailure: Bool = false
    private var rendererObservers: [NSObjectProtocol] = []

    // MainActor embedded subtitle cue windows (populated by worker, queried at ~12.5Hz by timer)
    private var embeddedTextCues: [TextSubtitleCue] = []
    private var embeddedBitmapCues: [BitmapSubtitleEntry] = []
    private var lastPublishedTextSub: String = ""
    private var lastPublishedBitmapID: UInt64 = 0
    private var nextBitmapCueID: UInt64 = 1

    internal init(displayLayer: AVSampleBufferDisplayLayer, isHeadless: Bool) {
        self.displayLayer = displayLayer
        self.isHeadless = isHeadless
        super.init()

        self.displayLayer.videoGravity = .resizeAspect
        self.displayLayer.preventsDisplaySleepDuringVideoPlayback = false
        self.audioRenderer.audioTimePitchAlgorithm = .timeDomain
        self.audioRenderer.volume = 1.0
        // Managed explicitly by our prebuffer + rebuffer gate so the synchronizer never silently stalls.
        self.synchronizer.delaysRateChangeUntilHasSufficientMediaData = false
        self.synchronizer.addRenderer(self.displayLayer)
        self.synchronizer.addRenderer(self.audioRenderer)

        if !isHeadless {
            let nc = NotificationCenter.default
            let videoFailObs = nc.addObserver(
                forName: .AVSampleBufferDisplayLayerFailedToDecode,
                object: self.displayLayer,
                queue: .main
            ) { [weak self] _ in
                Task { @MainActor [weak self] in
                    self?.recoverForegroundRenderingIfNeeded(force: true)
                }
            }
            let audioFlushObs = nc.addObserver(
                forName: .AVSampleBufferAudioRendererWasFlushedAutomatically,
                object: self.audioRenderer,
                queue: .main
            ) { [weak self] _ in
                Task { @MainActor [weak self] in
                    // Audio renderer flush MUST recover even during background audio-only drama mode (`[C-P1-2]`)!
                    self?.recoverForegroundRenderingIfNeeded(force: true, audioOnlyAllowed: true)
                }
            }
            self.rendererObservers = [videoFailObs, audioFlushObs]
        }
    }

    deinit {
        deinitLock.lock()
        let leakingSession = activeSessionForDeinit
        activeSessionForDeinit = nil
        deinitLock.unlock()
        leakingSession?.cancel()
        let nc = NotificationCenter.default
        for obs in rendererObservers {
            nc.removeObserver(obs)
        }
    }

    internal nonisolated static func verifyLGPL21Compliance() -> (isClean: Bool, buildConfiguration: String) {
        guard let cStr = frama_ff_avutil_configuration() else {
            return (false, "<unavailable>")
        }
        let config = String(cString: cStr)
        let lower = config.lowercased()
        let bannedSuffixes = [
            "gpl",
            "version3",
            "nonfree",
            "gnutls",
            "openssl",
            "gmp",
            "libx264",
            "libx265",
            "libsmbclient",
        ]
        let hasBanned = bannedSuffixes.contains { suffix in
            lower.contains(["-", "-enable-", suffix].joined())
        }
        return (!hasBanned, config)
    }

    // MARK: - Lifecycle & Transport API

    internal func load(_ request: FramaMediaLoadRequest) {
        stopActiveSession(resetRenderers: true)

        sessionGeneration &+= 1
        hasEnteredTerminalFailure = false
        let expectedGen = sessionGeneration
        durationSec = 0
        currentTimeSec = max(0, request.startPositionSec)
        isPlayingDesired = true
        audioDelaySec = 0.0
        subtitleDelaySec = 0.0
        isAudioOnlyBackground = false
        selectedAudioTrackID = nil
        selectedEmbeddedSubtitleTrackID = nil
        clearEmbeddedSubtitles()
        onStateChanged?(.loading)

        // Reset synchronizer & enqueue a serialized renderer flush barrier on `decodeQueue` so old
        // session teardown and new session frame enqueue NEVER race on `displayLayer`/`audioRenderer` (`[C-P0-02]`).
        let startCM = CMTime(seconds: currentTimeSec, preferredTimescale: 90_000)
        synchronizer.setRate(0.0, time: startCM)
        audioRenderer.isMuted = isMuted
        audioRenderer.volume = 1.0
        enqueueRendererFlushBarrier(removeImage: true)

        let session = WorkerSession(
            generation: expectedGen,
            request: request,
            displayLayer: displayLayer,
            audioRenderer: audioRenderer,
            synchronizer: synchronizer,
            isHeadless: isHeadless,
            initialSpeed: playbackSpeed,
            initialMuted: isMuted,
            initialAudioDelaySec: audioDelaySec,
            initialAudioOnly: isAudioOnlyBackground,
            demuxQueue: demuxQueue,
            decodeQueue: decodeQueue,
            onHandleDelta: onHandleDelta
        )
        session.owner = self
        activeSession = session
        deinitLock.lock()
        activeSessionForDeinit = session
        deinitLock.unlock()
        session.start()
        startUITimer()
    }

    internal func play() {
        isPlayingDesired = true
        activeSession?.setPlaying(true, speed: playbackSpeed)
        pipControllerForInvalidation?.invalidatePlaybackState()
    }

    internal func pause() {
        isPlayingDesired = false
        activeSession?.setPlaying(false, speed: playbackSpeed)
        pipControllerForInvalidation?.invalidatePlaybackState()
    }

    internal func _simulateRebufferingLockForTesting() {
        activeSession?._simulateRebufferingLockForTesting()
    }

    internal var _isRebufferingLockedForTesting: Bool {
        activeSession?._isRebufferingLockedForTesting ?? false
    }

    internal func seek(to seconds: Double) {
        let upper = durationSec > 0 ? durationSec : max(0, seconds)
        let clamped = max(0, min(upper, seconds))
        currentTimeSec = clamped
        clearEmbeddedSubtitles()
        if !isHeadless {
            // Single-owner renderer discipline (`[C-P0-02]`): MainActor only updates synchronizer clock;
            // `decodeQueue` exclusively executes `displayLayer.flush()` / `audioRenderer.flush()` on seek reset!
            let cm = CMTime(seconds: clamped, preferredTimescale: 90_000)
            synchronizer.setRate(0.0, time: cm)
        }
        activeSession?.requestSeek(to: clamped)
        pipControllerForInvalidation?.invalidatePlaybackState()
    }

    internal func stepFrame(forward: Bool) {
        pause()
        let delta = forward ? (1.0 / 24.0) : -(1.0 / 24.0)
        seek(to: max(0, currentTimeSec + delta))
    }

    internal func setSpeed(_ speed: Double) {
        let clamped = max(0.5, min(3.0, speed))
        playbackSpeed = clamped
        activeSession?.setSpeed(clamped)
        pipControllerForInvalidation?.invalidatePlaybackState()
    }

    internal func setMuted(_ muted: Bool) {
        isMuted = muted
        audioRenderer.isMuted = muted
        activeSession?.setMuted(muted)
    }

    internal func setAudioDelay(milliseconds: Int) {
        let nextDelay = Double(milliseconds) / 1000.0
        let delta = abs(nextDelay - audioDelaySec)
        audioDelaySec = nextDelay
        activeSession?.setAudioDelay(nextDelay)
        if delta > 0.005, activeSession != nil, currentTimeSec > 0.05 {
            // Halt synchronizer on MainActor BEFORE decodeQueue flushes audioRenderer (`[R11-CD-P1-02]`)
            if !isHeadless {
                synchronizer.setRate(0.0, time: synchronizer.currentTime())
            }
            // Re-anchor audio pipeline so previously queued 1.6s PCM buffers immediately reflect the new offset (`[C-P2-01]`)
            activeSession?.requestSeek(to: currentTimeSec)
        }
    }

    internal func setSubtitleDelay(seconds: Double) {
        subtitleDelaySec = seconds
        refreshEmbeddedSubtitlesAt(currentTimeSec)
    }

    internal func setAudioOnlyBackgroundMode(_ enabled: Bool) {
        // Guard against redundant transitions (e.g. pulling down Control Center / dismissing sheets
        // triggers `.active` while already in video mode) — prevents spurious black-screen seeks (`[C-P1-01]`)!
        guard isAudioOnlyBackground != enabled else { return }
        isAudioOnlyBackground = enabled
        activeSession?.setAudioOnly(enabled)
        if !enabled {
            // Halt synchronizer on MainActor BEFORE decodeQueue flushes audioRenderer (`[R11-CD-P1-02]`)
            if !isHeadless {
                synchronizer.setRate(0.0, time: synchronizer.currentTime())
            }
            // Re-sync display layer to current audio clock so video returns smoothly without black screen
            activeSession?.requestSeek(to: currentTimeSec)
        }
    }

    /// Invoked on foreground resume or decoder/audio automatic flush notifications (`[C-P1-01, C-P1-2]`):
    /// flushes & re-anchors when video lost its decode session OR audio renderer flushed (including background audio mode!).
    internal func recoverForegroundRenderingIfNeeded(force: Bool = false, audioOnlyAllowed: Bool = false) {
        guard !isHeadless, let session = activeSession else { return }
        if isAudioOnlyBackground && !audioOnlyAllowed { return }
        let needsVideoFlush = !isAudioOnlyBackground && (displayLayer.requiresFlushToResumeDecoding || displayLayer.status == .failed)
        let needsAudioFlush = audioRenderer.status == .failed
        guard force || needsVideoFlush || needsAudioFlush else { return }
        // Halt synchronizer clock on MainActor BEFORE decodeQueue flushes audioRenderer to avoid
        // `AVSampleBufferAudioRendererWasFlushedAutomatically` double-seek jitter (`[CD-08]`)!
        synchronizer.setRate(0.0, time: synchronizer.currentTime())
        session.requestSeek(to: currentTimeSec)
    }

    internal nonisolated func cancelForDeinit() {
        // Cancel the active WorkerSession IMMEDIATELY on the calling thread AND strongly retain `self`
        // across the one-shot MainActor shutdown Task so uiTimer/renderers NEVER escape deinit (`[C9-P1-02]`)!
        deinitLock.lock()
        let session = activeSessionForDeinit
        activeSessionForDeinit = nil
        deinitLock.unlock()
        session?.cancel()
        Task { @MainActor in
            self.shutdown()
        }
    }

    private struct UncheckedRendererFlushPair: @unchecked Sendable {
        let layer: AVSampleBufferDisplayLayer
        let audio: AVSampleBufferAudioRenderer
    }

    private func enqueueRendererFlushBarrier(removeImage: Bool) {
        guard !isHeadless else { return }
        let pair = UncheckedRendererFlushPair(layer: displayLayer, audio: audioRenderer)
        decodeQueue.async {
            if removeImage {
                pair.layer.flushAndRemoveImage()
            } else {
                pair.layer.flush()
            }
            pair.audio.flush()
        }
    }

    internal func selectAudioTrack(_ trackID: Int) {
        // Selecting the already-active audio track MUST be a no-op; freezing `synchronizer` without a
        // subsequent demux seek would permanently freeze video playback (`[R11-CD-P1-02]`)!
        guard trackID != selectedAudioTrackID else { return }
        selectedAudioTrackID = trackID
        if !isHeadless && activeSession != nil {
            // Freeze synchronizer rate on MainActor before decodeQueue flushes audioRenderer (`[CD-08]`)
            synchronizer.setRate(0.0, time: synchronizer.currentTime())
        }
        activeSession?.requestAudioTrackSwitch(trackID: trackID, resumeAtSec: currentTimeSec)
    }

    internal func selectEmbeddedSubtitleTrack(_ trackID: Int?) {
        let normalized = (trackID ?? 0) > 0 ? trackID : nil
        guard normalized != selectedEmbeddedSubtitleTrackID else { return }
        selectedEmbeddedSubtitleTrackID = normalized
        clearEmbeddedSubtitles()
        // Only enabling a new embedded subtitle track triggers a demux re-anchor + audioRenderer flush;
        // freeze synchronizer on MainActor beforehand (`[R11-CD-P1-02]`).
        if normalized != nil, !isHeadless, activeSession != nil {
            synchronizer.setRate(0.0, time: synchronizer.currentTime())
        }
        activeSession?.requestSubtitleTrackSwitch(trackID: normalized, resumeAtSec: currentTimeSec)
    }

    /// Defense-in-depth clock recovery when the worker skips an audio/subtitle switch (e.g. invalid ID or
    /// same underlying stream index) after MainActor pre-halted `synchronizer` (`[R11-CD-P1-02, R12-CD-P2-02]`).
    fileprivate func recoverClockAfterNoOpTrackSwitch(generation: UInt64) {
        guard generation == sessionGeneration, !hasEnteredTerminalFailure, !isHeadless else { return }
        guard let session = activeSession else { return }
        let snap = session.readClockSnapshot()
        guard snap.isOpened, snap.synchronizerStarted, !snap.isSeeking, !snap.isRebuffering else { return }
        if isPlayingDesired && synchronizer.rate == 0 {
            synchronizer.setRate(Float(playbackSpeed), time: synchronizer.currentTime())
        }
    }

    internal func shutdown() {
        stopActiveSession(resetRenderers: true)
    }

    internal func shutdownAsync() async {
        let closing = detachActiveSession(resetRenderers: true)
        if let closing {
            await closing.waitUntilStopped()
        }
    }

    private func stopActiveSession(resetRenderers: Bool) {
        _ = detachActiveSession(resetRenderers: resetRenderers)
    }

    private func detachActiveSession(resetRenderers: Bool) -> WorkerSession? {
        sessionGeneration &+= 1
        hasEnteredTerminalFailure = false
        uiTimer?.invalidate()
        uiTimer = nil
        let prior = activeSession
        activeSession = nil
        deinitLock.lock()
        activeSessionForDeinit = nil
        deinitLock.unlock()
        prior?.cancel()
        clearEmbeddedSubtitles()
        if resetRenderers {
            synchronizer.setRate(0.0, time: .zero)
            enqueueRendererFlushBarrier(removeImage: true)
        }
        isPlayingDesired = false
        return prior
    }

    // MARK: - Periodic UI Clock & Subtitle Sync

    private func startUITimer() {
        uiTimer?.invalidate()
        pausedTickSkipCounter = 0
        let timer = Timer(timeInterval: 0.08, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.handleUITick()
            }
        }
        RunLoop.main.add(timer, forMode: .common)
        uiTimer = timer
    }

    private func handleUITick() {
        guard let session = activeSession else { return }
        let snapshot = session.readClockSnapshot()
        guard snapshot.isOpened else { return }

        // Throttle paused UI wakeups from 12.5Hz -> 2.5Hz to save battery when idle (`[C-P3-04]`)
        if !isPlayingDesired && !snapshot.isSeeking {
            pausedTickSkipCounter &+= 1
            if pausedTickSkipCounter % 5 != 0 {
                return
            }
        } else {
            pausedTickSkipCounter = 0
        }

        let syncTime = synchronizer.currentTime().seconds
        let resolvedNow: Double
        if snapshot.isSeeking {
            resolvedNow = snapshot.seekTargetSec
        } else if isHeadless {
            resolvedNow = snapshot.headlessCurrentSec
        } else if snapshot.synchronizerStarted && syncTime.isFinite && syncTime >= 0 {
            resolvedNow = durationSec > 0 ? min(durationSec, syncTime) : syncTime
        } else {
            resolvedNow = currentTimeSec
        }

        currentTimeSec = resolvedNow
        let buffered = max(resolvedNow, snapshot.bufferedSec)
        onProgressTick?(resolvedNow, buffered, snapshot.droppedFrames)
        refreshEmbeddedSubtitlesAt(resolvedNow)

        if snapshot.reachedEOF && snapshot.queuesDrained && !snapshot.isSeeking {
            let nearEnd = durationSec <= 0
                || (resolvedNow >= max(0, durationSec - 0.35))
                || (snapshot.maxEnqueuedSec > 0 && resolvedNow >= snapshot.maxEnqueuedSec - 0.15)
            if nearEnd && isPlayingDesired {
                isPlayingDesired = false
                // Synchronize WorkerSession.isPlaying == false WITHOUT emitting a trailing async `.paused`
                // callback that would clobber `.ended` (`[CD-P1-01]`)!
                session.setPlaying(false, speed: playbackSpeed, notifyState: false)
                synchronizer.setRate(0.0, time: synchronizer.currentTime())
                onStateChanged?(.ended)
                onPlaybackEnded?()
                pipControllerForInvalidation?.invalidatePlaybackState()
            }
        }
    }

    // MARK: - Embedded Subtitle Window Management

    private func clearEmbeddedSubtitles() {
        embeddedTextCues.removeAll()
        embeddedBitmapCues.removeAll()
        if !lastPublishedTextSub.isEmpty {
            lastPublishedTextSub = ""
            onEmbeddedTextSubtitleChanged?("")
        }
        if lastPublishedBitmapID != 0 {
            lastPublishedBitmapID = 0
            onEmbeddedBitmapSubtitleChanged?(nil)
        }
    }

    fileprivate func receiveWorkerMetadata(_ meta: OpenedMetadata, generation: UInt64) {
        guard generation == sessionGeneration else { return }
        durationSec = meta.durationSec
        selectedAudioTrackID = meta.defaultAudioTrackID
        selectedEmbeddedSubtitleTrackID = meta.defaultSubtitleTrackID
        onMetadataReady?(meta)
        pipControllerForInvalidation?.invalidatePlaybackState()
    }

    fileprivate func receiveWorkerHardwareDecoderChanged(_ label: String, generation: UInt64) {
        guard generation == sessionGeneration else { return }
        onHardwareDecoderChanged?(label)
    }

    fileprivate func receiveWorkerState(_ newState: FramaPlaybackState, generation: UInt64) {
        guard generation == sessionGeneration else { return }
        // Once this generation enters `.failed`, ignore any trailing async `.buffering`/`.paused`/`.playing`
        // emitted by the winding-down `decodeQueue` so the error recovery banner is NEVER overwritten (`[R11-CD-P1-03]`)!
        if hasEnteredTerminalFailure {
            if case .failed = newState {
                return
            }
            return
        }
        // Defensive state-machine invariant (`[CD-01]`): keep `isPlayingDesired`, `WorkerSession.isPlaying`,
        // and system PiP playback state strictly aligned WITHOUT letting a trailing async `.paused` callback
        // overwrite `.failed` or `.ended`!
        switch newState {
        case .playing:
            if !isPlayingDesired {
                isPlayingDesired = true
            }
        case .paused, .ended, .idle, .failed:
            if isPlayingDesired {
                isPlayingDesired = false
                activeSession?.setPlaying(false, speed: playbackSpeed, notifyState: false)
            }
            if case .failed = newState {
                hasEnteredTerminalFailure = true
                activeSession?.cancel()
                if !isHeadless {
                    synchronizer.setRate(0.0, time: synchronizer.currentTime())
                }
            }
        case .loading, .buffering:
            break
        }
        onStateChanged?(newState)
        pipControllerForInvalidation?.invalidatePlaybackState()
    }

    fileprivate func appendEmbeddedTextCue(_ cue: TextSubtitleCue, generation: UInt64) {
        guard generation == sessionGeneration, selectedEmbeddedSubtitleTrackID != nil else { return }
        embeddedTextCues.append(cue)
        if embeddedTextCues.count > 128 {
            let cutoff = currentTimeSec - 0.5
            embeddedTextCues.removeAll { $0.endSec < cutoff }
            if embeddedTextCues.count > 128 {
                embeddedTextCues.removeFirst(embeddedTextCues.count - 128)
            }
        }
        refreshEmbeddedSubtitlesAt(currentTimeSec)
    }

    fileprivate func appendEmbeddedBitmapCue(
        startSec: Double,
        endSec: Double,
        cgImage: CGImage,
        normalizedRect: CGRect,
        isOpenEnded: Bool,
        generation: UInt64
    ) {
        guard generation == sessionGeneration, selectedEmbeddedSubtitleTrackID != nil else { return }
        // Truncate any prior open-ended PGS bitmap cue when a new display set arrives.
        for idx in embeddedBitmapCues.indices {
            if embeddedBitmapCues[idx].isOpenEnded && embeddedBitmapCues[idx].startSec <= startSec {
                embeddedBitmapCues[idx].endSec = max(embeddedBitmapCues[idx].startSec + 0.05, startSec)
                embeddedBitmapCues[idx].isOpenEnded = false
            }
        }
        let id = nextBitmapCueID
        nextBitmapCueID &+= 1
        embeddedBitmapCues.append(
            BitmapSubtitleEntry(
                id: id,
                startSec: startSec,
                endSec: endSec,
                cgImage: cgImage,
                normalizedRect: normalizedRect,
                isOpenEnded: isOpenEnded
            )
        )
        if embeddedBitmapCues.count > 32 {
            let cutoff = currentTimeSec - 0.5
            embeddedBitmapCues.removeAll { $0.endSec < cutoff }
            if embeddedBitmapCues.count > 32 {
                embeddedBitmapCues.removeFirst(embeddedBitmapCues.count - 32)
            }
        }
        refreshEmbeddedSubtitlesAt(currentTimeSec)
    }

    fileprivate func clearOpenEndedEmbeddedBitmapCues(at clearSec: Double, generation: UInt64) {
        guard generation == sessionGeneration, selectedEmbeddedSubtitleTrackID != nil else { return }
        var changed = false
        for idx in embeddedBitmapCues.indices {
            if embeddedBitmapCues[idx].isOpenEnded && embeddedBitmapCues[idx].startSec <= clearSec {
                embeddedBitmapCues[idx].endSec = max(embeddedBitmapCues[idx].startSec + 0.05, clearSec)
                embeddedBitmapCues[idx].isOpenEnded = false
                changed = true
            }
        }
        if changed {
            refreshEmbeddedSubtitlesAt(currentTimeSec)
        }
    }

    private func refreshEmbeddedSubtitlesAt(_ sec: Double) {
        guard selectedEmbeddedSubtitleTrackID != nil else { return }
        let adjusted = sec - subtitleDelaySec

        // 1. Text cues (ASS/SSA/SRT/WebVTT)
        let activeTexts = embeddedTextCues
            .filter { adjusted >= $0.startSec && adjusted <= $0.endSec }
            .map(\.text)
        let mergedText = activeTexts.joined(separator: "\n")
        if mergedText != lastPublishedTextSub {
            lastPublishedTextSub = mergedText
            onEmbeddedTextSubtitleChanged?(mergedText)
        }

        // 2. Graphical bitmap cues (Blu-ray PGS / DVD VobSub / DVB)
        if let activeBmp = embeddedBitmapCues.last(where: { adjusted >= $0.startSec && adjusted <= $0.endSec }) {
            if activeBmp.id != lastPublishedBitmapID {
                lastPublishedBitmapID = activeBmp.id
                onEmbeddedBitmapSubtitleChanged?(
                    FramaSubtitleBitmapCue(
                        id: activeBmp.id,
                        cgImage: activeBmp.cgImage,
                        normalizedRect: activeBmp.normalizedRect
                    )
                )
            }
        } else if lastPublishedBitmapID != 0 {
            lastPublishedBitmapID = 0
            onEmbeddedBitmapSubtitleChanged?(nil)
        }
    }
}

// MARK: - Native iOS/iPadOS PiP Delegate (Supports ALL Containers Including MKV & TS!)

extension FFmpegSampleBufferBackend: AVPictureInPictureSampleBufferPlaybackDelegate {
    internal nonisolated func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        setPlaying playing: Bool
    ) {
        Task { @MainActor [weak self] in
            self?.onPiPControlRequest?(.setPlaying(playing))
        }
    }

    internal nonisolated func pictureInPictureControllerTimeRangeForPlayback(
        _ pictureInPictureController: AVPictureInPictureController
    ) -> CMTimeRange {
        return MainActor.assumeIsolated {
            guard self.durationSec > 0 else {
                return CMTimeRange(start: .zero, duration: .positiveInfinity)
            }
            return CMTimeRange(
                start: .zero,
                duration: CMTime(seconds: self.durationSec, preferredTimescale: 600)
            )
        }
    }

    internal nonisolated func pictureInPictureControllerIsPlaybackPaused(
        _ pictureInPictureController: AVPictureInPictureController
    ) -> Bool {
        return MainActor.assumeIsolated {
            !self.isPlayingDesired
        }
    }

    internal nonisolated func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        didTransitionToRenderSize newRenderSize: CMVideoDimensions
    ) {
        // AVSampleBufferDisplayLayer scales natively via videoGravity
    }

    internal nonisolated func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        skipByInterval skipInterval: CMTime,
        completion completionHandler: @escaping () -> Void
    ) {
        let delta = skipInterval.seconds
        Task { @MainActor [weak self] in
            if delta.isFinite {
                self?.onPiPControlRequest?(.skipBy(delta))
            }
            completionHandler()
        }
    }
}

// MARK: - Thread-Safe Bounded AVPacket Prefetch Queue

private struct QueuedPacket {
    var packet: UnsafeMutablePointer<AVPacket>?
    let streamIndex: Int32
    let ptsSec: Double?
    let dtsSec: Double?
    let durSec: Double?
    let byteSize: Int
    let isKeyframe: Bool
    let serial: UInt64
}

private struct PacketRingBuffer {
    private var storage: [QueuedPacket?] = []
    private var head: Int = 0
    private var tail: Int = 0
    private(set) var count: Int = 0
    private(set) var totalBytes: Int = 0
    private(set) var minPtsSec: Double?
    private(set) var maxPtsSec: Double?

    mutating func push(_ item: QueuedPacket) {
        if count == storage.count {
            grow()
        }
        storage[tail] = item
        tail = (tail + 1) % storage.count
        count += 1
        totalBytes += item.byteSize
        if let pts = item.ptsSec {
            if minPtsSec == nil { minPtsSec = pts }
            if let curMax = maxPtsSec {
                if pts > curMax { maxPtsSec = pts }
            } else {
                maxPtsSec = pts
            }
        }
    }

    mutating func pop() -> QueuedPacket? {
        guard count > 0, let item = storage[head] else { return nil }
        storage[head] = nil
        head = (head + 1) % storage.count
        count -= 1
        totalBytes = max(0, totalBytes - item.byteSize)
        if count == 0 {
            minPtsSec = nil
            maxPtsSec = nil
        } else if let nextItem = storage[head], let pts = nextItem.ptsSec {
            minPtsSec = pts
        }
        return item
    }

    mutating func clear() {
        while var item = pop() {
            if item.packet != nil {
                av_packet_free(&item.packet)
            }
        }
        head = 0
        tail = 0
        count = 0
        totalBytes = 0
        minPtsSec = nil
        maxPtsSec = nil
    }

    var peekPtsSec: Double? {
        guard count > 0 else { return nil }
        return storage[head]?.ptsSec
    }

    var bufferedDurationSec: Double {
        guard let lo = minPtsSec, let hi = maxPtsSec, hi >= lo else { return 0 }
        return hi - lo
    }

    private mutating func grow() {
        let newCap = max(64, storage.count * 2)
        var newStorage = [QueuedPacket?](repeating: nil, count: newCap)
        for i in 0..<count {
            newStorage[i] = storage[(head + i) % storage.count]
        }
        storage = newStorage
        head = 0
        tail = count
    }
}

private struct StreamColorMetadata {
    var primaries: CFString?
    var transfer: CFString?
    var ycbcrMatrix: CFString?
    var fullRange: Bool = false
    var mdcvData: Data?
    var clliData: Data?
    var sarNum: Int32 = 1
    var sarDen: Int32 = 1
}

private enum VideoDecodeMode: Equatable {
    case compressedDolbyVisionPassthrough
    case libavcodecVideoToolbox
    case libavcodecSoftwareCPU
}

// MARK: - Decoupled Demux Producer + Decode/Render Consumer Worker

private final class WorkerSession: @unchecked Sendable {
    struct ClockSnapshot {
        var isOpened: Bool = false
        var isSeeking: Bool = false
        var seekTargetSec: Double = 0
        var bufferedSec: Double = 0
        var maxEnqueuedSec: Double = 0
        var headlessCurrentSec: Double = 0
        var droppedFrames: Int64 = 0
        var enqueuedVideoFrames: Int64 = 0
        var synchronizerStarted: Bool = false
        var isRebuffering: Bool = false
        var reachedEOF: Bool = false
        var queuesDrained: Bool = false
    }

    // Generous yet iOS-safe network prefetch budget (~10s of 40Mbps 4K UHD, ~35s of 10Mbps 1080p)
    private static let maxPrefetchBytes: Int = 48 * 1024 * 1024
    private static let maxPrefetchDurationSec: Double = 12.0
    private static let startupPrebufferSec: Double = 0.65
    private static let rebufferResumeSec: Double = 1.5
    private static let rendererLeadTargetSec: Double = 1.6

    private let generation: UInt64
    private let request: FramaMediaLoadRequest
    private let displayLayer: AVSampleBufferDisplayLayer
    private let audioRenderer: AVSampleBufferAudioRenderer
    private let synchronizer: AVSampleBufferRenderSynchronizer
    private let isHeadless: Bool
    private let demuxQueue: DispatchQueue
    private let decodeQueue: DispatchQueue
    private let onHandleDelta: ((Int) -> Void)?

    weak var owner: FFmpegSampleBufferBackend?

    private let stateLock = NSLock()
    private let queueCond = NSCondition()

    // Protected by `stateLock`
    private var cancelled = false
    private var isPlaying: Bool
    private var isRebufferingLocked: Bool = false
    private var playbackSpeed: Double
    private var isMuted: Bool
    private var audioDelaySec: Double
    private var isAudioOnly: Bool
    private var pendingSeekSec: Double?
    private var pendingAudioTrackSwitch: (trackID: Int, resumeAtSec: Double)?
    private var pendingSubtitleTrackSwitch: (trackID: Int?, resumeAtSec: Double)?
    private var activeProbeTask: URLSessionDataTask?
    private var activeProbeSemaphore: DispatchSemaphore?
    private var clock = ClockSnapshot()

    private struct ImmutableStreamSnapshot {
        let codecpar: UnsafeMutablePointer<AVCodecParameters>
        let timeBase: AVRational
    }

    // Protected by `queueCond`
    private var videoPackets = PacketRingBuffer()
    private var audioPackets = PacketRingBuffer()
    private var subtitlePackets = PacketRingBuffer()
    private var demuxReachedEOF: Bool = false
    private var demuxExited: Bool = false
    private var currentSerial: UInt64 = 1
    private var pendingDecodeResetSerial: UInt64 = 0
    private var pendingDecodeResetFloorSec: Double = 0.0
    private var pendingDecodeAudioStreamIdx: Int32? = nil
    private var pendingDecodeSubtitleStreamIdx: Int32?? = nil

    private let interruptFlag: OpaquePointer?
    private let stopGroup = DispatchGroup()

    // Owned by `demuxQueue` after opening; `decodeQueue` NEVER touches `fmtCtx` or demux stream indices (`[C-P0-02]`)!
    private var fmtCtx: UnsafeMutablePointer<AVFormatContext>?
    private var videoStreamIndex: Int32 = -1
    private var audioStreamIndex: Int32 = -1
    private var subtitleStreamIndex: Int32 = -1
    private var audioStreamMap: [Int: Int32] = [:]
    private var subtitleStreamMap: [Int: Int32] = [:]
    private var streamSnapshots: [Int32: ImmutableStreamSnapshot] = [:]
    private var baseStartSec: Double = 0.0
    private var videoWidth: Int = 0
    private var videoHeight: Int = 0
    private var videoFrameDurationSec: Double = 1.0 / 24.0
    private var videoTimeBase = AVRational(num: 1, den: 1000)
    private var audioTimeBase = AVRational(num: 1, den: 1000)
    private var subtitleTimeBase = AVRational(num: 1, den: 1000)
    private var videoColorMeta = StreamColorMetadata()
    private var videoCodecID: AVCodecID = AV_CODEC_ID_NONE
    private var hasDolbyVisionP5orP8: Bool = false

    // Owned EXCLUSIVELY on `decodeQueue`
    private var decodeAudioStreamIndex: Int32 = -1
    private var decodeSubtitleStreamIndex: Int32 = -1
    private var decodeAudioTimeBase = AVRational(num: 1, den: 1000)
    private var decodeSubtitleTimeBase = AVRational(num: 1, den: 1000)
    private var decodeSerial: UInt64 = 1
    private var activeVideoMode: VideoDecodeMode = .libavcodecVideoToolbox
    private var videoFormatDesc: CMVideoFormatDescription?
    private var videoInputIsAnnexB: Bool = false
    private var videoDecCtx: UnsafeMutablePointer<AVCodecContext>?
    private var swsCtx: OpaquePointer?
    private var nv12PixelBufferPool: CVPixelBufferPool?
    private var nv12PoolSize: (Int, Int, Bool) = (0, 0, false)
    private var p010PixelBufferPool: CVPixelBufferPool?
    private var p010PoolSize: (Int, Int) = (0, 0)
    private var bgraPixelBufferPool: CVPixelBufferPool?
    private var bgraPoolSize: (Int, Int) = (0, 0)
    private var awaitingKeyframeAfterReset: Bool = false
    private var seekDisplayFloorSec: Double = 0.0
    private var lastSynthesizedVideoPtsSec: Double = -1.0
    private var lastSynthesizedVideoDtsSec: Double = -10.0
    private var lastEnqueuedVideoPtsSec: Double = 0.0
    private var lastEnqueuedAudioPtsSec: Double = 0.0
    private var consecutiveVideoSendFailures: Int = 0
    private var packetsFedWithoutVideoOutput: Int = 0
    private var passthroughFailures: Int = 0
    private var hasOutputAnyVideoFrameInMode: Bool = false
    private var reportedSoftwareFallbackLabel: Bool = false
    private var consecutiveImplicitSoftFrames: Int = 0
    private var recentGOPPackets: [UnsafeMutablePointer<AVPacket>] = []
    private let maxGOPReplayPackets = 90

    // Audio decoder + reusable Float32 48kHz stereo scratch buffer (decodeQueue only)
    private let outAudioSampleRate: Int32 = 48_000
    private let outAudioChannels: Int32 = 2
    private var audioDecCtx: UnsafeMutablePointer<AVCodecContext>?
    private var swrCtx: OpaquePointer?
    private var swrInputSampleRate: Int32 = 0
    private var swrInputSampleFormat: Int32 = -1
    private var swrInputChannels: Int32 = 0
    private var audioFormatDesc: CMAudioFormatDescription?
    private var audioScratchBuffer: [UInt8] = []
    private var nextAudioPtsSec: Double = 0.0
    private var hasValidAudioPts: Bool = false

    // Subtitle decoder (decodeQueue only)
    private var subDecCtx: UnsafeMutablePointer<AVCodecContext>?

    // Synchronizer startup & rebuffer gate (decodeQueue only)
    private var synchronizerStarted: Bool = false
    private var isRebufferingPaused: Bool = false
    private var underrunStartTime: CFAbsoluteTime = 0
    private var initialEnqueuedVideoFrames: Int = 0
    private var initialEnqueuedAudioFrames: Int = 0
    private var firstPlayableVideoPtsSec: Double?
    private var firstPlayableAudioPtsSec: Double?
    private var initialPlaybackAnchorSec: Double = 0.0
    private var decodersFlushedForEOF: Bool = false

    init(
        generation: UInt64,
        request: FramaMediaLoadRequest,
        displayLayer: AVSampleBufferDisplayLayer,
        audioRenderer: AVSampleBufferAudioRenderer,
        synchronizer: AVSampleBufferRenderSynchronizer,
        isHeadless: Bool,
        initialSpeed: Double,
        initialMuted: Bool,
        initialAudioDelaySec: Double,
        initialAudioOnly: Bool,
        demuxQueue: DispatchQueue,
        decodeQueue: DispatchQueue,
        onHandleDelta: ((Int) -> Void)?
    ) {
        self.generation = generation
        self.request = request
        self.displayLayer = displayLayer
        self.audioRenderer = audioRenderer
        self.synchronizer = synchronizer
        self.isHeadless = isHeadless
        self.isPlaying = true
        self.playbackSpeed = initialSpeed
        self.isMuted = initialMuted
        self.audioDelaySec = initialAudioDelaySec
        self.isAudioOnly = initialAudioOnly
        self.demuxQueue = demuxQueue
        self.decodeQueue = decodeQueue
        self.onHandleDelta = onHandleDelta
        self.interruptFlag = frama_ff_interrupt_create()
    }

    deinit {
        if let flag = interruptFlag {
            frama_ff_interrupt_destroy(flag)
        }
    }

    func start() {
        // Capture `stopGroup` strongly and pair `leave()` at the outermost closure scope so rapid session
        // superseding NEVER deallocates an unbalanced DispatchGroup (`DISPATCH_CLIENT_CRASH` `[C-P0-2]`)!
        let group = stopGroup
        group.enter()
        demuxQueue.async { [weak self] in
            defer { group.leave() }
            guard let self else { return }
            self.runDemuxAndCoordinate()
        }
    }

    func cancel() {
        stateLock.lock()
        cancelled = true
        let probeTask = activeProbeTask
        let probeSem = activeProbeSemaphore
        activeProbeTask = nil
        activeProbeSemaphore = nil
        stateLock.unlock()

        probeTask?.cancel()
        probeSem?.signal()
        if let flag = interruptFlag {
            frama_ff_interrupt_abort(flag)
        }
        queueCond.lock()
        queueCond.broadcast()
        queueCond.unlock()
    }

    func waitUntilStopped() async {
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            stopGroup.notify(queue: DispatchQueue.global(qos: .userInitiated)) {
                cont.resume()
            }
        }
    }

    func readClockSnapshot() -> ClockSnapshot {
        stateLock.lock()
        defer { stateLock.unlock() }
        var snap = clock
        snap.isRebuffering = isRebufferingLocked
        return snap
    }

    func _simulateRebufferingLockForTesting() {
        stateLock.lock()
        isRebufferingLocked = true
        stateLock.unlock()
    }

    var _isRebufferingLockedForTesting: Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return isRebufferingLocked
    }

    func setPlaying(_ playing: Bool, speed: Double, notifyState: Bool = true) {
        stateLock.lock()
        isPlaying = playing
        playbackSpeed = speed
        let opened = clock.isOpened
        let started = clock.synchronizerStarted
        let rebuffering = isRebufferingLocked
        let hasPendingReset = clock.isSeeking
            || pendingSeekSec != nil
            || pendingAudioTrackSwitch != nil
            || pendingSubtitleTrackSwitch != nil
        stateLock.unlock()

        queueCond.lock()
        queueCond.broadcast()
        queueCond.unlock()

        guard opened, started, !isHeadless else { return }
        // Do not force clock rate > 0 while decoder is actively rebuffering OR a seek/track-switch flush is pending (`[C-P1-1, R12-CD-P2-02]`)!
        if playing && (rebuffering || hasPendingReset) { return }
        guard notifyState else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let nowCancelled = self.cancelled
            let livePlaying = self.isPlaying
            let liveSpeed = self.playbackSpeed
            let liveRebuf = self.isRebufferingLocked
            let livePendingReset = self.clock.isSeeking
                || self.pendingSeekSec != nil
                || self.pendingAudioTrackSwitch != nil
                || self.pendingSubtitleTrackSwitch != nil
            self.stateLock.unlock()
            guard !nowCancelled else { return }
            if livePlaying && (liveRebuf || livePendingReset) { return }
            let now = self.synchronizer.currentTime()
            self.synchronizer.setRate(livePlaying ? Float(liveSpeed) : 0.0, time: now.isValid ? now : .zero)
            self.owner?.receiveWorkerState(livePlaying ? .playing : .paused, generation: self.generation)
        }
    }

    func setSpeed(_ speed: Double) {
        stateLock.lock()
        playbackSpeed = speed
        let playing = isPlaying
        let opened = clock.isOpened
        let started = clock.synchronizerStarted
        stateLock.unlock()
        guard opened, started, !isHeadless, playing else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self, !self.isCancelled() else { return }
            if self.synchronizer.rate > 0 {
                self.synchronizer.rate = Float(speed)
            }
        }
    }

    func setMuted(_ muted: Bool) {
        stateLock.lock()
        isMuted = muted
        stateLock.unlock()
    }

    func setAudioDelay(_ sec: Double) {
        stateLock.lock()
        audioDelaySec = sec
        stateLock.unlock()
    }

    func setAudioOnly(_ enabled: Bool) {
        stateLock.lock()
        isAudioOnly = enabled
        stateLock.unlock()
        queueCond.lock()
        queueCond.broadcast()
        queueCond.unlock()
    }

    func requestSeek(to sec: Double) {
        stateLock.lock()
        pendingSeekSec = max(0, sec)
        clock.isSeeking = true
        clock.seekTargetSec = max(0, sec)
        clock.reachedEOF = false
        clock.queuesDrained = false
        stateLock.unlock()
        queueCond.lock()
        queueCond.broadcast()
        queueCond.unlock()
    }

    func requestAudioTrackSwitch(trackID: Int, resumeAtSec: Double) {
        stateLock.lock()
        pendingAudioTrackSwitch = (trackID, max(0, resumeAtSec))
        stateLock.unlock()
        queueCond.lock()
        queueCond.broadcast()
        queueCond.unlock()
    }

    func requestSubtitleTrackSwitch(trackID: Int?, resumeAtSec: Double) {
        stateLock.lock()
        pendingSubtitleTrackSwitch = (trackID, max(0, resumeAtSec))
        stateLock.unlock()
        queueCond.lock()
        queueCond.broadcast()
        queueCond.unlock()
    }

    private func isCancelled() -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return cancelled
    }

    // MARK: - Demux Producer Lifecycle (`demuxQueue`)

    private func runDemuxAndCoordinate() {
        var decoderSpawned = false
        let decodeDoneGroup = DispatchGroup()

        defer {
            queueCond.lock()
            demuxExited = true
            queueCond.broadcast()
            queueCond.unlock()

            if decoderSpawned {
                decodeDoneGroup.wait()
            }
            cleanupAllResources()
        }

        if !isHeadless {
            // Route through the single serialized `FramaAudioSessionCoordinator` so rapid item switches
            // can NEVER race a stale `setActive(false)` against a fresh playback session (`[CD-P1-03]`)!
            FramaAudioSessionCoordinator.shared.ensureActiveForRendering()
        }

        let openResult = openInputAndInspectStreams()
        guard case .success(let metadata) = openResult else {
            if case .failure(let message) = openResult, !isCancelled() {
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.owner?.receiveWorkerState(.failed(FramaRedactor.redactText(message)), generation: self.generation)
                }
            }
            return
        }

        initialPlaybackAnchorSec = max(0, request.startPositionSec)
        if initialPlaybackAnchorSec > 0.25 {
            performDemuxSeekLocked(to: initialPlaybackAnchorSec, flushDecodeSide: false)
        } else {
            seekDisplayFloorSec = 0.0
        }

        stateLock.lock()
        clock.isOpened = true
        clock.headlessCurrentSec = initialPlaybackAnchorSec
        clock.bufferedSec = initialPlaybackAnchorSec
        stateLock.unlock()

        DispatchQueue.main.async { [weak self] in
            guard let self, !self.isCancelled() else { return }
            self.owner?.receiveWorkerMetadata(metadata, generation: self.generation)
            if self.isHeadless {
                self.owner?.receiveWorkerState(.playing, generation: self.generation)
            }
        }

        // Launch decoupled decode & render consumer thread
        decoderSpawned = true
        decodeDoneGroup.enter()
        decodeQueue.async { [weak self] in
            defer { decodeDoneGroup.leave() }
            self?.runDecodeLoop()
        }

        guard let readPkt = av_packet_alloc() else { return }
        defer {
            var p: UnsafeMutablePointer<AVPacket>? = readPkt
            av_packet_free(&p)
        }

        let eofCode = frama_ff_averror_eof()
        let eagainCode = frama_ff_averror_eagain()
        let exitCode = frama_ff_averror_exit()

        while !isCancelled() {
            // 1. Handle Seek / Track switches with zero delay
            handlePendingDemuxControlCommands()
            if isCancelled() { break }

            // 2. Backpressure: pause reading only when prefetch queue hits byte OR duration cap
            queueCond.lock()
            while !isCancelled() && !hasPendingDemuxCommands() && isPrefetchFullLocked() {
                stateLock.lock()
                let currentlyPlaying = isPlaying
                stateLock.unlock()
                let waitSec: TimeInterval = currentlyPlaying ? 0.05 : 0.25
                queueCond.wait(until: Date(timeIntervalSinceNow: waitSec))
            }
            let activeSerial = currentSerial
            queueCond.unlock()

            if isCancelled() { break }
            if hasPendingDemuxCommands() { continue }

            // 3. Read next container packet (runs independently of displayLayer / audioRenderer)
            guard let fmt = fmtCtx else { break }
            av_packet_unref(readPkt)
            let readRet = av_read_frame(fmt, readPkt)

            if readRet == eofCode {
                queueCond.lock()
                demuxReachedEOF = true
                queueCond.broadcast()
                queueCond.unlock()

                stateLock.lock()
                clock.reachedEOF = true
                stateLock.unlock()

                // Stay idle until Seek or Cancel
                queueCond.lock()
                while !isCancelled() && !hasPendingDemuxCommands() {
                    queueCond.wait(until: Date(timeIntervalSinceNow: 0.06))
                }
                queueCond.unlock()
                continue
            }

            if readRet < 0 {
                if readRet == eagainCode {
                    Thread.sleep(forTimeInterval: 0.008)
                    continue
                }
                if readRet == exitCode || isCancelled() {
                    break
                }
                let errMsg = formatFFmpegError(readRet)
                let failedGen = self.generation
                let ownerRef = self.owner
                // Terminate `decodeQueue` immediately so draining ring buffers NEVER emit a trailing `.buffering`
                // state after this terminal read error (`[R11-CD-P1-03]`)!
                cancel()
                DispatchQueue.main.async {
                    ownerRef?.receiveWorkerState(.failed(FramaRedactor.redactText("播放中断：\(errMsg)")), generation: failedGen)
                }
                break
            }

            // 4. Move packet payload zero-copy into the matching stream's prefetch ring buffer
            let sIdx = readPkt.pointee.stream_index
            if sIdx == videoStreamIndex || sIdx == audioStreamIndex || sIdx == subtitleStreamIndex {
                guard let movedPkt = av_packet_alloc() else { continue }
                av_packet_move_ref(movedPkt, readPkt)

                let tb: AVRational
                if sIdx == videoStreamIndex {
                    tb = videoTimeBase
                } else if sIdx == audioStreamIndex {
                    tb = audioTimeBase
                } else {
                    tb = subtitleTimeBase
                }
                let nopts = frama_ff_nopts_value()
                let rawPts = movedPkt.pointee.pts != nopts ? movedPkt.pointee.pts : movedPkt.pointee.dts
                let ptsSec: Double? = (rawPts != nopts && tb.den > 0)
                    ? (Double(rawPts) * Double(tb.num) / Double(tb.den) - baseStartSec)
                    : nil
                let dtsSec: Double? = (movedPkt.pointee.dts != nopts && tb.den > 0)
                    ? (Double(movedPkt.pointee.dts) * Double(tb.num) / Double(tb.den) - baseStartSec)
                    : nil
                let durSec: Double? = (movedPkt.pointee.duration > 0 && tb.den > 0)
                    ? (Double(movedPkt.pointee.duration) * Double(tb.num) / Double(tb.den))
                    : nil
                let byteSize = max(64, Int(movedPkt.pointee.size))
                let isKey = (movedPkt.pointee.flags & AV_PKT_FLAG_KEY) != 0

                let queued = QueuedPacket(
                    packet: movedPkt,
                    streamIndex: sIdx,
                    ptsSec: ptsSec,
                    dtsSec: dtsSec,
                    durSec: durSec,
                    byteSize: byteSize,
                    isKeyframe: isKey,
                    serial: activeSerial
                )

                queueCond.lock()
                if activeSerial == currentSerial {
                    if sIdx == videoStreamIndex {
                        videoPackets.push(queued)
                    } else if sIdx == audioStreamIndex {
                        audioPackets.push(queued)
                    } else {
                        subtitlePackets.push(queued)
                    }
                    updateBufferedProgressLocked()
                    queueCond.broadcast()
                } else {
                    var stale: UnsafeMutablePointer<AVPacket>? = movedPkt
                    av_packet_free(&stale)
                }
                queueCond.unlock()
            }
        }
    }

    private func isPrefetchFullLocked() -> Bool {
        let totalBytes = videoPackets.totalBytes + audioPackets.totalBytes + subtitlePackets.totalBytes
        if totalBytes >= Self.maxPrefetchBytes {
            return true
        }
        let hasVideo = videoStreamIndex >= 0
        let hasAudio = audioStreamIndex >= 0
        let vDur = videoPackets.bufferedDurationSec
        let aDur = audioPackets.bufferedDurationSec
        if hasVideo && hasAudio {
            // Keep reading until BOTH tracks have reached comfortable lead (or byte cap)
            return vDur >= Self.maxPrefetchDurationSec && aDur >= Self.maxPrefetchDurationSec
        } else if hasVideo {
            return vDur >= Self.maxPrefetchDurationSec
        } else if hasAudio {
            return aDur >= Self.maxPrefetchDurationSec
        }
        return false
    }

    private func updateBufferedProgressLocked() {
        let vMax = videoPackets.maxPtsSec
        let aMax = audioPackets.maxPtsSec
        let candidate: Double
        if let v = vMax, let a = aMax {
            candidate = min(v, a)
        } else {
            candidate = vMax ?? aMax ?? 0
        }
        if candidate > 0 {
            stateLock.lock()
            if candidate > clock.bufferedSec {
                clock.bufferedSec = candidate
            }
            stateLock.unlock()
        }
    }

    // MARK: - Decode & Render Consumer Loop (`decodeQueue`)

    private func runDecodeLoop() {
        guard let decodedFrame = av_frame_alloc() else { return }
        defer {
            var f: UnsafeMutablePointer<AVFrame>? = decodedFrame
            av_frame_free(&f)
            clearGOPReplayCache()
        }

        while !isCancelled() {
            // 1. Apply pending reset / track switch signaled by `demuxQueue`
            applyPendingDecodeSideCommands()
            if isCancelled() { break }

            // 2. Snapshot current queue & playback state
            stateLock.lock()
            let skipVideo = isAudioOnly
            let desiredPlay = isPlaying
            let speed = playbackSpeed
            let seekingNow = clock.isSeeking
            stateLock.unlock()

            if seekingNow {
                queueCond.lock()
                if !isCancelled() && pendingDecodeResetSerial == 0 && !demuxExited {
                    queueCond.wait(until: Date(timeIntervalSinceNow: 0.01))
                }
                queueCond.unlock()
                continue
            }

            let syncNow = isHeadless ? readClockSnapshot().headlessCurrentSec : synchronizer.currentTime().seconds
            let validNow = syncNow.isFinite ? syncNow : initialPlaybackAnchorSec

            // Respect each renderer's independent readiness AND lead cap so neither queue starves nor overflows!
            let videoReadyForFeed: Bool = {
                guard videoStreamIndex >= 0, !skipVideo else { return false }
                if isHeadless {
                    return !synchronizerStarted || (lastEnqueuedVideoPtsSec - validNow) < 1.5
                }
                if displayLayer.status == .failed {
                    handleDisplayLayerFailure()
                }
                if !displayLayer.isReadyForMoreMediaData {
                    return false
                }
                if synchronizerStarted && (lastEnqueuedVideoPtsSec - validNow) > Self.rendererLeadTargetSec {
                    return false
                }
                return true
            }()

            let audioReadyForFeed: Bool = {
                guard decodeAudioStreamIndex >= 0 else { return false }
                if isHeadless {
                    return !synchronizerStarted || (lastEnqueuedAudioPtsSec - validNow) < 1.5
                }
                if audioRenderer.status == .failed {
                    audioRenderer.flush()
                }
                if !audioRenderer.isReadyForMoreMediaData {
                    return false
                }
                if synchronizerStarted && (lastEnqueuedAudioPtsSec - validNow) > Self.rendererLeadTargetSec {
                    return false
                }
                return true
            }()

            // 3. Pop next ready packet(s) under `queueCond`
            var nextSub: QueuedPacket?
            var nextVideo: QueuedPacket?
            var nextAudio: QueuedPacket?
            var isEOF = false
            var queuesEmpty = false
            var queuedVideoSec = 0.0
            var queuedAudioSec = 0.0
            var queuedVideoCount = 0
            var queuedAudioCount = 0

            queueCond.lock()
            if pendingDecodeResetSerial == 0 && pendingDecodeAudioStreamIdx == nil && pendingDecodeSubtitleStreamIdx == nil {
                // PTS-paced subtitle decoding (<= 4.0s lead) prevents 12s demux prefetch from flooding
                // the bitmap cue buffer and evicting the currently displayed PGS/ASS subtitle.
                if subtitlePackets.count > 0 {
                    let subPts = subtitlePackets.peekPtsSec
                    if subPts == nil || subPts! <= validNow + 4.0 {
                        nextSub = subtitlePackets.pop()
                    }
                }
                if videoReadyForFeed && videoPackets.count > 0 {
                    nextVideo = videoPackets.pop()
                } else if skipVideo && videoPackets.count > 0 {
                    // Drain discarded video packets in audio-only background mode so demuxer doesn't stall
                    if var dropped = videoPackets.pop(), dropped.packet != nil {
                        av_packet_free(&dropped.packet)
                    }
                }
                if audioReadyForFeed && audioPackets.count > 0 {
                    nextAudio = audioPackets.pop()
                }
                isEOF = demuxReachedEOF
                queuedVideoCount = videoPackets.count
                queuedAudioCount = audioPackets.count
                queuedVideoSec = videoPackets.bufferedDurationSec
                queuedAudioSec = audioPackets.bufferedDurationSec
                queuesEmpty = (queuedVideoCount == 0 || skipVideo) && (queuedAudioCount == 0)

                if nextSub != nil || nextVideo != nil || nextAudio != nil {
                    queueCond.broadcast() // Wake demux producer immediately
                } else if !isCancelled() && !demuxExited {
                    // Back off to 250ms while paused & renderer buffers are saturated so the SoC can idle;
                    // play/seek/track/cancel all call `queueCond.broadcast()` for 0ms instant wakeup.
                    let idlePollSec: TimeInterval = (!desiredPlay && !videoReadyForFeed && !audioReadyForFeed) ? 0.25 : 0.012
                    queueCond.wait(until: Date(timeIntervalSinceNow: idlePollSec))
                }
            }
            queueCond.unlock()

            if isCancelled() { break }

            // 4. Process popped packets on `decodeQueue`
            if var subItem = nextSub {
                if subItem.serial == decodeSerial, let pkt = subItem.packet {
                    processSubtitlePacket(pkt)
                }
                if subItem.packet != nil {
                    av_packet_free(&subItem.packet)
                }
            }

            if var videoItem = nextVideo {
                if videoItem.serial == decodeSerial, let pkt = videoItem.packet {
                    processVideoPacket(pkt, item: videoItem, decodedFrame: decodedFrame)
                }
                if videoItem.packet != nil {
                    av_packet_free(&videoItem.packet)
                }
            }

            if var audioItem = nextAudio {
                if audioItem.serial == decodeSerial, let pkt = audioItem.packet {
                    processAudioPacket(pkt, decodedFrame: decodedFrame)
                }
                if audioItem.packet != nil {
                    av_packet_free(&audioItem.packet)
                }
            }

            // 5. Handle EOF flush once queues drain completely
            if isEOF && queuesEmpty {
                if !decodersFlushedForEOF {
                    decodersFlushedForEOF = true
                    flushDecodersAtEOF(decodedFrame: decodedFrame)
                }
                startSynchronizerIfReady(force: true, queuedVideoSec: 0, queuedAudioSec: 0, isEOF: true)
                if isRebufferingPaused {
                    resumeFromRebuffering(desiredPlay: desiredPlay, speed: speed)
                }
                stateLock.lock()
                clock.queuesDrained = true
                stateLock.unlock()

                queueCond.lock()
                if !isCancelled() && pendingDecodeResetSerial == 0 && !demuxExited {
                    queueCond.wait(until: Date(timeIntervalSinceNow: 0.04))
                }
                queueCond.unlock()
                continue
            }

            // 6. Startup prebuffer gate & runtime rebuffering protection
            if !synchronizerStarted {
                startSynchronizerIfReady(
                    force: false,
                    queuedVideoSec: queuedVideoSec,
                    queuedAudioSec: queuedAudioSec,
                    isEOF: isEOF
                )
            } else if !isHeadless && desiredPlay {
                evaluateRebufferingState(
                    nowSec: validNow,
                    skipVideo: skipVideo,
                    queuedVideoCount: queuedVideoCount,
                    queuedAudioCount: queuedAudioCount,
                    queuedVideoSec: queuedVideoSec,
                    queuedAudioSec: queuedAudioSec,
                    isEOF: isEOF,
                    speed: speed
                )
            }
        }
    }

    private func evaluateRebufferingState(
        nowSec: Double,
        skipVideo: Bool,
        queuedVideoCount: Int,
        queuedAudioCount: Int,
        queuedVideoSec: Double,
        queuedAudioSec: Double,
        isEOF: Bool,
        speed: Double
    ) {
        let needVideo = (videoStreamIndex >= 0) && !skipVideo
        let needAudio = (decodeAudioStreamIndex >= 0) && (audioDecCtx != nil)

        let videoStarved = needVideo && queuedVideoCount == 0 && (lastEnqueuedVideoPtsSec - nowSec) < 0.06
        let audioStarved = needAudio && queuedAudioCount == 0 && (lastEnqueuedAudioPtsSec - nowSec) < 0.06

        if !isRebufferingPaused {
            if !isEOF && (videoStarved || audioStarved) {
                let nowWall = CFAbsoluteTimeGetCurrent()
                if underrunStartTime == 0 {
                    underrunStartTime = nowWall
                } else if (nowWall - underrunStartTime) >= 0.14 {
                    isRebufferingPaused = true
                    stateLock.lock()
                    isRebufferingLocked = true
                    stateLock.unlock()
                    underrunStartTime = 0
                    let expectedSerial = decodeSerial
                    DispatchQueue.main.async { [weak self] in
                        guard let self, !self.isCancelled(), self.isLatestSerial(expectedSerial) else { return }
                        let cur = self.synchronizer.currentTime()
                        self.synchronizer.setRate(0.0, time: cur.isValid ? cur : .zero)
                        self.owner?.receiveWorkerState(.buffering, generation: self.generation)
                    }
                }
            } else {
                underrunStartTime = 0
            }
        } else {
            let videoRecovered = !needVideo || isEOF || queuedVideoSec >= Self.rebufferResumeSec || (lastEnqueuedVideoPtsSec - nowSec) >= Self.rebufferResumeSec
            let audioRecovered = !needAudio || isEOF || queuedAudioSec >= Self.rebufferResumeSec || (lastEnqueuedAudioPtsSec - nowSec) >= Self.rebufferResumeSec
            if videoRecovered && audioRecovered {
                resumeFromRebuffering(desiredPlay: true, speed: speed)
            }
        }
    }

    private func isLatestSerial(_ serial: UInt64) -> Bool {
        queueCond.lock()
        defer { queueCond.unlock() }
        return serial == currentSerial
    }

    private func resumeFromRebuffering(desiredPlay: Bool, speed: Double) {
        isRebufferingPaused = false
        stateLock.lock()
        isRebufferingLocked = false
        stateLock.unlock()
        underrunStartTime = 0
        guard !isHeadless else { return }
        let expectedSerial = decodeSerial
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            // Re-read authoritative `isPlaying` & `playbackSpeed` under lock on MainActor so a manual pause
            // pressed during rebuffering is NEVER overwritten (`[C-P1-1]`)!
            self.stateLock.lock()
            let nowCancelled = self.cancelled
            let livePlaying = self.isPlaying
            let liveSpeed = self.playbackSpeed
            self.stateLock.unlock()
            guard !nowCancelled, self.isLatestSerial(expectedSerial) else { return }
            let cur = self.synchronizer.currentTime()
            self.synchronizer.setRate(livePlaying ? Float(liveSpeed) : 0.0, time: cur.isValid ? cur : .zero)
            self.owner?.receiveWorkerState(livePlaying ? .playing : .paused, generation: self.generation)
        }
    }

    // MARK: - Open & Stream Inspection

    private enum OpenResult {
        case success(FFmpegSampleBufferBackend.OpenedMetadata)
        case failure(String)
    }

    private func openInputAndInspectStreams() -> OpenResult {
        let urlStr = request.streamURL.isFileURL ? request.streamURL.path : request.streamURL.absoluteString
        let headersCRLF: String = request.httpHeaders
            .map { "\($0.key): \($0.value)" }
            .joined(separator: "\r\n") + (request.httpHeaders.isEmpty ? "" : "\r\n")

        var openedCtx: UnsafeMutablePointer<AVFormatContext>?
        let openRet: Int32 = urlStr.withCString { cURL in
            headersCRLF.withCString { cHeaders in
                frama_ff_open_input(
                    &openedCtx,
                    cURL,
                    headersCRLF.isEmpty ? nil : cHeaders,
                    interruptFlag,
                    15_000_000
                )
            }
        }
        guard openRet >= 0, let fmt = openedCtx else {
            let ffErr = formatFFmpegError(openRet)
            if let loopbackDetail = probeLoopbackFailureDetailIfApplicable() {
                return .failure("无法打开当前媒体流（\(loopbackDetail)）")
            }
            return .failure("无法打开当前媒体流（\(ffErr)）")
        }
        fmtCtx = fmt
        onHandleDelta?(1)

        let nopts = frama_ff_nopts_value()
        let durationSec: Double = {
            if fmt.pointee.duration != nopts && fmt.pointee.duration > 0 {
                return Double(fmt.pointee.duration) / Double(AV_TIME_BASE)
            }
            return 0
        }()

        let streamCount = Int(fmt.pointee.nb_streams)
        guard let streamsPtr = fmt.pointee.streams else {
            return .failure("媒体容器未包含有效音视频轨道")
        }

        var bestVideoIdx: Int32 = -1
        var audioTracks: [FramaPlayerTrack] = []
        var subtitleTracks: [FramaPlayerTrack] = []
        var defaultAudioID: Int?
        var defaultSubtitleID: Int?

        audioStreamMap.removeAll()
        subtitleStreamMap.removeAll()

        for i in 0..<streamCount {
            guard let stream = streamsPtr[i], let codecpar = stream.pointee.codecpar else { continue }
            let disp = stream.pointee.disposition
            let isAttachedPic = (disp & AV_DISPOSITION_ATTACHED_PIC) != 0
            let isDefault = (disp & AV_DISPOSITION_DEFAULT) != 0

            switch codecpar.pointee.codec_type {
            case AVMEDIA_TYPE_VIDEO:
                if !isAttachedPic && bestVideoIdx < 0 {
                    bestVideoIdx = Int32(i)
                }
            case AVMEDIA_TYPE_AUDIO:
                let trackID = audioTracks.count + 1
                audioStreamMap[trackID] = Int32(i)
                let lang = streamDictString(stream, key: "language")
                let titleRaw = streamDictString(stream, key: "title")
                let codecName = codecShortName(codecpar.pointee.codec_id)
                let channels = Int(frama_ff_codecpar_channels(codecpar))
                let label = resolvedTrackTitle(
                    rawTitle: titleRaw,
                    language: lang,
                    codec: codecName,
                    channels: channels,
                    fallbackPrefix: "音轨",
                    index: trackID
                )
                audioTracks.append(
                    FramaPlayerTrack(
                        id: "ff-a-\(trackID)",
                        kind: .audio,
                        mpvTrackID: trackID,
                        title: label,
                        language: lang,
                        codec: codecName,
                        channels: channels > 0 ? channels : nil,
                        isDefault: isDefault
                    )
                )
                if isDefault && defaultAudioID == nil {
                    defaultAudioID = trackID
                }
            case AVMEDIA_TYPE_SUBTITLE:
                let trackID = subtitleTracks.count + 1
                subtitleStreamMap[trackID] = Int32(i)
                let lang = streamDictString(stream, key: "language")
                let titleRaw = streamDictString(stream, key: "title")
                let codecName = codecShortName(codecpar.pointee.codec_id)
                let label = resolvedTrackTitle(
                    rawTitle: titleRaw,
                    language: lang,
                    codec: codecName,
                    channels: nil,
                    fallbackPrefix: "内封字幕",
                    index: trackID
                )
                subtitleTracks.append(
                    FramaPlayerTrack(
                        id: "ff-s-\(trackID)",
                        kind: .subtitle,
                        mpvTrackID: trackID,
                        title: label,
                        language: lang,
                        codec: codecName,
                        channels: nil,
                        isDefault: isDefault
                    )
                )
                if isDefault && defaultSubtitleID == nil {
                    defaultSubtitleID = trackID
                }
            default:
                break
            }
        }

        if defaultAudioID == nil, let firstAudio = audioTracks.first {
            defaultAudioID = firstAudio.mpvTrackID
        }
        if defaultSubtitleID == nil {
            defaultSubtitleID = subtitleTracks.first(where: {
                FramaLanguageMatcher.matches(trackLanguage: $0.language, trackTitle: $0.title, preferredCode: "zh")
            })?.mpvTrackID
        }

        videoStreamIndex = bestVideoIdx
        audioStreamIndex = defaultAudioID.flatMap { audioStreamMap[$0] } ?? -1
        subtitleStreamIndex = defaultSubtitleID.flatMap { subtitleStreamMap[$0] } ?? -1
        decodeAudioStreamIndex = audioStreamIndex
        decodeSubtitleStreamIndex = subtitleStreamIndex

        guard videoStreamIndex >= 0 || audioStreamIndex >= 0 else {
            return .failure("该文件未包含可解码的音视频轨道")
        }

        // Snapshot immutable `AVCodecParameters` + `time_base` copies for every stream BEFORE launching
        // `decodeQueue` so `decodeQueue` NEVER dereferences `fmtCtx->streams` concurrently (`[C-P0-02]`).
        freeStreamSnapshots()
        let totalStreamCount = Int(fmt.pointee.nb_streams)
        for idx in 0..<totalStreamCount {
            guard let s = streamsPtr[idx], let srcPar = s.pointee.codecpar,
                  let copyPar = avcodec_parameters_alloc()
            else { continue }
            if avcodec_parameters_copy(copyPar, srcPar) >= 0 {
                streamSnapshots[Int32(idx)] = ImmutableStreamSnapshot(
                    codecpar: copyPar,
                    timeBase: s.pointee.time_base
                )
            } else {
                var p: UnsafeMutablePointer<AVCodecParameters>? = copyPar
                avcodec_parameters_free(&p)
            }
        }

        // Compute consistent non-negative container start anchor across format & active A/V streams
        if fmt.pointee.start_time != nopts && fmt.pointee.start_time >= 0 {
            baseStartSec = Double(fmt.pointee.start_time) / Double(AV_TIME_BASE)
        } else {
            var startCandidates: [Double] = []
            for sIdx in [videoStreamIndex, audioStreamIndex] where sIdx >= 0 {
                if let s = streamsPtr[Int(sIdx)], s.pointee.start_time != nopts, s.pointee.start_time >= 0, s.pointee.time_base.den > 0 {
                    let stSec = Double(s.pointee.start_time) * Double(s.pointee.time_base.num) / Double(s.pointee.time_base.den)
                    startCandidates.append(stSec)
                }
            }
            baseStartSec = startCandidates.min() ?? 0.0
        }

        var videoCodecLabel = ""
        var hwDecoderLabel = "VideoToolbox Hardware"
        var pixelFormatLabel = ""
        var primariesLabel = ""
        var transferLabel = ""
        var fpsValue: Double = 0
        var bitrateMbps: Double = 0

        if videoStreamIndex >= 0, let vStream = streamsPtr[Int(videoStreamIndex)], let vPar = vStream.pointee.codecpar {
            videoTimeBase = vStream.pointee.time_base
            videoCodecID = vPar.pointee.codec_id
            videoWidth = Int(vPar.pointee.width)
            videoHeight = Int(vPar.pointee.height)
            videoCodecLabel = codecShortName(videoCodecID)
            pixelFormatLabel = pixelFormatName(vPar.pointee.format)
            primariesLabel = colorPrimariesName(vPar.pointee.color_primaries)
            transferLabel = colorTransferName(vPar.pointee.color_trc)

            let doviBox = frama_ff_stream_get_dovi_box(vStream)
            if doviBox.valid != 0 {
                transferLabel = "Dolby Vision P\(doviBox.dv_profile)"
                hasDolbyVisionP5orP8 = (doviBox.dv_profile == 5 || doviBox.dv_profile == 8)
            } else {
                hasDolbyVisionP5orP8 = false
            }

            let fr = av_guess_frame_rate(fmt, vStream, nil)
            if fr.num > 0 && fr.den > 0 {
                fpsValue = Double(fr.num) / Double(fr.den)
                if fpsValue >= 5.0 && fpsValue <= 240.0 {
                    videoFrameDurationSec = 1.0 / fpsValue
                }
            }
            if vPar.pointee.bit_rate > 0 {
                bitrateMbps = Double(vPar.pointee.bit_rate) / 1_000_000.0
            } else if fmt.pointee.bit_rate > 0 {
                bitrateMbps = Double(fmt.pointee.bit_rate) / 1_000_000.0
            }

            // Capture full stream color & HDR10 metadata for both passthrough and decoded CVPixelBuffer attachment
            let hdr10 = frama_ff_stream_get_hdr10_metadata(vStream)
            videoColorMeta = StreamColorMetadata(
                primaries: coreVideoPrimaries(vPar.pointee.color_primaries),
                transfer: coreVideoTransferFunction(vPar.pointee.color_trc),
                ycbcrMatrix: coreVideoYCbCrMatrix(vPar.pointee.color_space),
                fullRange: (vPar.pointee.color_range == AVCOL_RANGE_JPEG),
                mdcvData: hdr10.has_mdcv != 0 ? withUnsafeBytes(of: hdr10.mdcv) { Data($0) } : nil,
                clliData: hdr10.has_clli != 0 ? withUnsafeBytes(of: hdr10.clli) { Data($0) } : nil,
                sarNum: vPar.pointee.sample_aspect_ratio.num,
                sarDen: vPar.pointee.sample_aspect_ratio.den
            )

            if !setupVideoPipeline(for: vStream) {
                return .failure("暂不支持该视频编码格式（\(videoCodecLabel)）")
            }
            switch activeVideoMode {
            case .compressedDolbyVisionPassthrough:
                hwDecoderLabel = "VideoToolbox Dolby Vision EDR"
            case .libavcodecVideoToolbox:
                hwDecoderLabel = "VideoToolbox Hardware (Zero-Copy)"
            case .libavcodecSoftwareCPU:
                hwDecoderLabel = "FFmpeg Multi-Core CPU"
            }
        }

        var audioCodecLabel = ""
        if audioStreamIndex >= 0 {
            if openAudioDecoder(forStreamIndex: audioStreamIndex),
               let aStream = streamsPtr[Int(audioStreamIndex)],
               let aPar = aStream.pointee.codecpar
            {
                audioTimeBase = aStream.pointee.time_base
                decodeAudioTimeBase = audioTimeBase
                audioCodecLabel = codecShortName(aPar.pointee.codec_id)
            } else {
                // Initial audio track failed to open (`[R13-CD-P1-1]`): try fallback tracks cleanly so video NEVER deadlocks!
                var openedFallback = false
                for candidateTrack in audioTracks {
                    guard let candIdx = audioStreamMap[candidateTrack.mpvTrackID],
                          candIdx != audioStreamIndex
                    else { continue }
                    if openAudioDecoder(forStreamIndex: candIdx),
                       let candStream = streamsPtr[Int(candIdx)],
                       let candPar = candStream.pointee.codecpar
                    {
                        audioStreamIndex = candIdx
                        decodeAudioStreamIndex = candIdx
                        defaultAudioID = candidateTrack.mpvTrackID
                        audioTimeBase = candStream.pointee.time_base
                        decodeAudioTimeBase = audioTimeBase
                        audioCodecLabel = codecShortName(candPar.pointee.codec_id)
                        openedFallback = true
                        break
                    }
                }
                if !openedFallback {
                    FramaLog.warning(FramaLog.player, "iOS FFmpeg: no decodable audio track available; degrading gracefully to video-only playback")
                    audioStreamIndex = -1
                    decodeAudioStreamIndex = -1
                    defaultAudioID = nil
                    audioCodecLabel = ""
                    if videoStreamIndex < 0 {
                        return .failure("暂不支持该文件的音频编码格式")
                    }
                }
            }
        }

        if subtitleStreamIndex >= 0, let sStream = streamsPtr[Int(subtitleStreamIndex)] {
            subtitleTimeBase = sStream.pointee.time_base
            decodeSubtitleTimeBase = subtitleTimeBase
            _ = openSubtitleDecoder(forStreamIndex: subtitleStreamIndex)
        }

        // Parse container chapters
        var chapters: [FramaChapterMarker] = []
        let nbChapters = Int(fmt.pointee.nb_chapters)
        if nbChapters > 0, let chaptersPtr = fmt.pointee.chapters {
            chapters.reserveCapacity(min(nbChapters, 128))
            for idx in 0..<min(nbChapters, 128) {
                guard let ch = chaptersPtr[idx] else { continue }
                let tb = ch.pointee.time_base
                let startSec = (tb.den > 0) ? max(0, Double(ch.pointee.start) * Double(tb.num) / Double(tb.den) - baseStartSec) : 0
                let title = frama_ff_chapter_title(ch).map { String(cString: $0) }?.trimmingCharacters(in: .whitespacesAndNewlines)
                chapters.append(
                    FramaChapterMarker(
                        id: idx,
                        title: (title?.isEmpty == false ? title! : "章节 \(idx + 1)"),
                        timeSec: startSec
                    )
                )
            }
        }

        return .success(
            FFmpegSampleBufferBackend.OpenedMetadata(
                durationSec: durationSec,
                audioTracks: audioTracks,
                subtitleTracks: subtitleTracks,
                chapters: chapters,
                defaultAudioTrackID: defaultAudioID,
                defaultSubtitleTrackID: defaultSubtitleID,
                videoCodec: videoCodecLabel,
                audioCodec: audioCodecLabel,
                hardwareDecoder: hwDecoderLabel,
                pixelFormat: pixelFormatLabel,
                colorPrimaries: primariesLabel,
                transferGamma: transferLabel,
                videoWidth: videoWidth,
                videoHeight: videoHeight,
                containerFPS: fpsValue,
                videoBitrateMbps: bitrateMbps
            )
        )
    }

    // MARK: - Video Pipeline Selection (Dolby Vision Direct vs VideoToolbox Zero-Copy vs Multi-Core CPU)

    /// Determines whether Apple iOS VideoToolbox natively supports hardware decoding for this stream.
    /// Explicitly rejects H.264 10-bit (High10), 4:2:2/4:4:4, Monochrome/Gray (4:0:0), interlaced streams,
    /// and legacy codecs (VC-1, MPEG-2, MPEG-4) so they go straight to fast CPU decoding with zero black screens.
    internal static func isStreamVideoToolboxHardwareEligible(
        codecID: AVCodecID,
        pixFmt: AVPixelFormat,
        profile: Int32,
        fieldOrder: AVFieldOrder
    ) -> Bool {
        // Interlaced streams (PAFF/MBAFF) frequently produce black/stuttering output on iOS VT; use CPU deinterlace/decode
        let isInterlaced = (fieldOrder == AV_FIELD_TT || fieldOrder == AV_FIELD_BB || fieldOrder == AV_FIELD_TB || fieldOrder == AV_FIELD_BT)
        if isInterlaced {
            return false
        }

        switch codecID {
        case AV_CODEC_ID_H264:
            // iOS VideoToolbox strictly supports 8-bit limited-range 4:2:0 H.264 (`yuv420p`)!
            // Reject High10 (110), High422 (122), High444 (244), Full-Range `yuvj420p` (triggers VT err=-12906),
            // and monochrome/gray/10-bit/422/444 pixel formats so they go directly to fast multi-core CPU decode.
            if profile == 110 || profile == 122 || profile == 244 || profile == 44 {
                return false
            }
            return pixFmt == AV_PIX_FMT_NONE || pixFmt == AV_PIX_FMT_YUV420P

        case AV_CODEC_ID_HEVC:
            // Apple Silicon VideoToolbox natively hardware-decodes 8-bit & 10-bit 4:2:0 HEVC (Main / Main10)
            return pixFmt == AV_PIX_FMT_NONE
                || pixFmt == AV_PIX_FMT_YUV420P
                || pixFmt == AV_PIX_FMT_YUVJ420P
                || pixFmt == AV_PIX_FMT_YUV420P10LE
                || pixFmt == AV_PIX_FMT_YUV420P10BE

        case AV_CODEC_ID_VP9, AV_CODEC_ID_AV1:
            return pixFmt == AV_PIX_FMT_NONE
                || pixFmt == AV_PIX_FMT_YUV420P
                || pixFmt == AV_PIX_FMT_YUV420P10LE

        default:
            return false
        }
    }

    private func setupVideoPipeline(for stream: UnsafeMutablePointer<AVStream>) -> Bool {
        guard let par = stream.pointee.codecpar else { return false }
        let cid = par.pointee.codec_id
        let pixFmt = AVPixelFormat(rawValue: par.pointee.format)

        videoFormatDesc = nil
        videoInputIsAnnexB = false
        consecutiveVideoSendFailures = 0
        packetsFedWithoutVideoOutput = 0
        passthroughFailures = 0
        hasOutputAnyVideoFrameInMode = false

        // 1. Dolby Vision Profile 5 / Profile 8 HEVC with valid 4-byte NALU `hvcC`: use native `dvh1` EDR passthrough
        //    (with automatic runtime circuit-breaker fallback to libavcodec HDR10 if `displayLayer` ever fails!)
        if cid == AV_CODEC_ID_HEVC && hasDolbyVisionP5orP8
            && Self.isStreamVideoToolboxHardwareEligible(
                codecID: cid,
                pixFmt: pixFmt,
                profile: par.pointee.profile,
                fieldOrder: par.pointee.field_order
            )
        {
            if let ptr = par.pointee.extradata, par.pointee.extradata_size >= 23 {
                let extradataBytes = Data(bytes: ptr, count: Int(par.pointee.extradata_size))
                let isValid4ByteHVCC = !isAnnexBBuffer(extradataBytes)
                    && extradataBytes[0] == 1
                    && (extradataBytes[21] & 0x03) == 3
                if isValid4ByteHVCC,
                   let desc = buildDirectHardwareFormatDescription(stream: stream, codecpar: par, extradata: extradataBytes)
                {
                    videoFormatDesc = desc
                    activeVideoMode = .compressedDolbyVisionPassthrough
                    return true
                }
            }
        }

        // 2. Default production path for ALL HEVC HDR10/HLG/SDR, H.264, VP9, AV1:
        //    `libavcodec` + Apple VideoToolbox hardware decoding producing presentation-ordered zero-copy
        //    `CVPixelBuffer`s (eliminates MKV B-pyramid DTS stutter completely while keeping full HDR10 EDR!).
        let vtEligible = Self.isStreamVideoToolboxHardwareEligible(
            codecID: cid,
            pixFmt: pixFmt,
            profile: par.pointee.profile,
            fieldOrder: par.pointee.field_order
        )
        if vtEligible && openLibavcodecVideoDecoder(forStreamIndex: videoStreamIndex, enableVideoToolbox: true) {
            return true
        }

        // 3. Universal multi-core CPU fallback (H.264 High10, 4:0:0 Gray/Monochrome, VC-1, MPEG-2, interlaced, etc.)
        return openLibavcodecVideoDecoder(forStreamIndex: videoStreamIndex, enableVideoToolbox: false)
    }

    private func openLibavcodecVideoDecoder(forStreamIndex streamIdx: Int32, enableVideoToolbox: Bool) -> Bool {
        if let old = videoDecCtx {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = old
            avcodec_free_context(&ptr)
            videoDecCtx = nil
        }
        guard let snap = streamSnapshots[streamIdx],
              let codec = avcodec_find_decoder(snap.codecpar.pointee.codec_id),
              let ctx = avcodec_alloc_context3(codec)
        else {
            return false
        }
        if avcodec_parameters_to_context(ctx, snap.codecpar) < 0 {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = ctx
            avcodec_free_context(&ptr)
            return false
        }

        var usingVT = false
        if enableVideoToolbox {
            // CRITICAL: FFmpeg VideoToolbox hardware acceleration MUST use `thread_count = 1`;
            // multi-threaded frame decoding causes VT session lock contention & frame drops!
            ctx.pointee.thread_count = 1
            if frama_ff_codec_enable_videotoolbox(ctx) >= 0 {
                usingVT = true
            } else {
                ctx.pointee.thread_count = 0
            }
        } else {
            ctx.pointee.thread_count = 0
        }

        if avcodec_open2(ctx, codec, nil) < 0 {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = ctx
            avcodec_free_context(&ptr)
            if usingVT {
                return openLibavcodecVideoDecoder(forStreamIndex: streamIdx, enableVideoToolbox: false)
            }
            return false
        }

        videoDecCtx = ctx
        activeVideoMode = usingVT ? .libavcodecVideoToolbox : .libavcodecSoftwareCPU
        consecutiveVideoSendFailures = 0
        packetsFedWithoutVideoOutput = 0
        hasOutputAnyVideoFrameInMode = false
        return true
    }

    /// Runtime circuit breaker: seamlessly downgrades from compressed DV passthrough -> VideoToolbox -> CPU
    /// and replays cached GOP packets from the last keyframe so the user never sees a permanent black screen!
    private func fallbackVideoDecoderAtRuntime(decodedFrame: UnsafeMutablePointer<AVFrame>) {
        guard videoStreamIndex >= 0, streamSnapshots[videoStreamIndex] != nil else { return }

        let nextTryVT: Bool
        switch activeVideoMode {
        case .compressedDolbyVisionPassthrough:
            nextTryVT = true
        case .libavcodecVideoToolbox:
            nextTryVT = false
        case .libavcodecSoftwareCPU:
            return // Already on software CPU decoder
        }

        videoFormatDesc = nil
        displayLayer.flush()
        guard openLibavcodecVideoDecoder(forStreamIndex: videoStreamIndex, enableVideoToolbox: nextTryVT) else {
            return
        }
        let updatedLabel = (activeVideoMode == .libavcodecVideoToolbox)
            ? "VideoToolbox Hardware (Zero-Copy)"
            : "FFmpeg Multi-Core CPU"
        DispatchQueue.main.async { [weak self] in
            guard let self, !self.isCancelled() else { return }
            self.owner?.receiveWorkerHardwareDecoderChanged(updatedLabel, generation: self.generation)
        }

        // Replay buffered packets from the most recent keyframe so video resumes immediately;
        // if GOP cache was already cleared after implicit soft frames, await the next keyframe
        // to avoid feeding unreferenced P/B frames into the fresh software decoder (`[R11-CD-P2-04]`)!
        guard let vCtx = videoDecCtx else { return }
        let replayList = recentGOPPackets
        if replayList.isEmpty {
            awaitingKeyframeAfterReset = true
            return
        }
        for pkt in replayList {
            if avcodec_send_packet(vCtx, pkt) >= 0 {
                drainDecodedVideoFrames(from: vCtx, streamTimeBase: videoTimeBase, frame: decodedFrame)
            }
        }
    }

    private func handleDisplayLayerFailure() {
        displayLayer.flush()
        if activeVideoMode == .compressedDolbyVisionPassthrough {
            passthroughFailures += 1
            if passthroughFailures >= 2 {
                // Trigger fallback to libavcodec VideoToolbox HDR10 on next packet
                if let f = av_frame_alloc() {
                    fallbackVideoDecoderAtRuntime(decodedFrame: f)
                    var fp: UnsafeMutablePointer<AVFrame>? = f
                    av_frame_free(&fp)
                }
                return
            }
        }
        awaitingKeyframeAfterReset = true
    }

    private func cachePacketForGOPReplay(_ pkt: UnsafeMutablePointer<AVPacket>, isKeyframe: Bool) {
        // Keep only the current GOP before first successful frame output so runtime fallback is instant & bounded
        guard !hasOutputAnyVideoFrameInMode else {
            if !recentGOPPackets.isEmpty {
                clearGOPReplayCache()
            }
            return
        }
        if isKeyframe {
            clearGOPReplayCache()
        }
        guard recentGOPPackets.count < maxGOPReplayPackets else { return }
        if let clone = av_packet_clone(pkt) {
            recentGOPPackets.append(clone)
        }
    }

    private func clearGOPReplayCache() {
        for p in recentGOPPackets {
            var ptr: UnsafeMutablePointer<AVPacket>? = p
            av_packet_free(&ptr)
        }
        recentGOPPackets.removeAll(keepingCapacity: false)
    }

    private func buildDirectHardwareFormatDescription(
        stream: UnsafeMutablePointer<AVStream>,
        codecpar: UnsafeMutablePointer<AVCodecParameters>,
        extradata: Data
    ) -> CMVideoFormatDescription? {
        let cid = codecpar.pointee.codec_id
        var atoms: [String: Data] = [:]
        var preferredCodecType: CMVideoCodecType = (cid == AV_CODEC_ID_HEVC) ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264

        if cid == AV_CODEC_ID_HEVC {
            atoms["hvcC"] = extradata
            let dovi = frama_ff_stream_get_dovi_box(stream)
            if dovi.valid != 0 {
                let doviData = withUnsafeBytes(of: dovi.data) { Data($0) }
                atoms[dovi.is_dvvc != 0 ? "dvvC" : "dvcC"] = doviData
                if dovi.dv_profile == 5 || dovi.dv_profile == 8 {
                    preferredCodecType = kCMVideoCodecType_DolbyVisionHEVC
                }
            }
        } else {
            atoms["avcC"] = extradata
        }

        var extensions: [String: Any] = [
            kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms as String: atoms,
            kCMFormatDescriptionExtension_FullRangeVideo as String: videoColorMeta.fullRange,
        ]
        if let primaries = videoColorMeta.primaries {
            extensions[kCMFormatDescriptionExtension_ColorPrimaries as String] = primaries
        }
        if let transfer = videoColorMeta.transfer {
            extensions[kCMFormatDescriptionExtension_TransferFunction as String] = transfer
        }
        if let matrix = videoColorMeta.ycbcrMatrix {
            extensions[kCMFormatDescriptionExtension_YCbCrMatrix as String] = matrix
        }
        if let mdcv = videoColorMeta.mdcvData {
            extensions[kCMFormatDescriptionExtension_MasteringDisplayColorVolume as String] = mdcv
        }
        if let clli = videoColorMeta.clliData {
            extensions[kCMFormatDescriptionExtension_ContentLightLevelInfo as String] = clli
        }
        if videoColorMeta.sarNum > 0 && videoColorMeta.sarDen > 0 && videoColorMeta.sarNum != videoColorMeta.sarDen {
            extensions[kCMFormatDescriptionExtension_PixelAspectRatio as String] = [
                kCMFormatDescriptionKey_PixelAspectRatioHorizontalSpacing as String: Int(videoColorMeta.sarNum),
                kCMFormatDescriptionKey_PixelAspectRatioVerticalSpacing as String: Int(videoColorMeta.sarDen),
            ]
        }

        var outDesc: CMVideoFormatDescription?
        let status = CMVideoFormatDescriptionCreate(
            allocator: kCFAllocatorDefault,
            codecType: preferredCodecType,
            width: codecpar.pointee.width,
            height: codecpar.pointee.height,
            extensions: extensions as CFDictionary,
            formatDescriptionOut: &outDesc
        )
        return status == noErr ? outDesc : nil
    }

    // MARK: - Audio & Subtitle Decoder Setup

    private func rebuildAudioResamplerIfNeeded(
        sampleRate: Int32,
        sampleFormat: Int32,
        channelLayout: UnsafePointer<AVChannelLayout>?,
        nbChannels: Int32
    ) -> Bool {
        let effectiveRate = sampleRate > 0 ? sampleRate : outAudioSampleRate
        let effectiveChannels = max(1, nbChannels)
        guard sampleFormat >= 0 else { return false }
        if swrCtx != nil,
           swrInputSampleRate == effectiveRate,
           swrInputSampleFormat == sampleFormat,
           swrInputChannels == effectiveChannels
        {
            return true
        }

        if let existing = swrCtx {
            var ptr: OpaquePointer? = existing
            swr_free(&ptr)
            swrCtx = nil
        }
        swrInputSampleRate = 0
        swrInputSampleFormat = -1
        swrInputChannels = 0

        var outLayout = AVChannelLayout()
        av_channel_layout_default(&outLayout, outAudioChannels)
        defer { av_channel_layout_uninit(&outLayout) }

        var inLayout = AVChannelLayout()
        if let srcLayout = channelLayout, srcLayout.pointee.nb_channels > 0 {
            av_channel_layout_copy(&inLayout, srcLayout)
        } else {
            av_channel_layout_default(&inLayout, effectiveChannels)
        }
        defer { av_channel_layout_uninit(&inLayout) }

        var newSwr: OpaquePointer?
        let rc = swr_alloc_set_opts2(
            &newSwr,
            &outLayout,
            AV_SAMPLE_FMT_FLT,
            outAudioSampleRate,
            &inLayout,
            AVSampleFormat(rawValue: sampleFormat),
            effectiveRate,
            0,
            nil
        )
        guard rc >= 0, let initialized = newSwr else {
            if let leaked = newSwr {
                var ptr: OpaquePointer? = leaked
                swr_free(&ptr)
            }
            return false
        }
        if swr_init(initialized) < 0 {
            var ptr: OpaquePointer? = initialized
            swr_free(&ptr)
            return false
        }

        swrCtx = initialized
        swrInputSampleRate = effectiveRate
        swrInputSampleFormat = sampleFormat
        swrInputChannels = effectiveChannels
        return true
    }

    private func openAudioDecoder(forStreamIndex streamIdx: Int32) -> Bool {
        closeAudioDecoder()
        guard let snap = streamSnapshots[streamIdx],
              let codec = avcodec_find_decoder(snap.codecpar.pointee.codec_id),
              let ctx = avcodec_alloc_context3(codec)
        else {
            return false
        }
        if avcodec_parameters_to_context(ctx, snap.codecpar) < 0 {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = ctx
            avcodec_free_context(&ptr)
            return false
        }
        if avcodec_open2(ctx, codec, nil) < 0 {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = ctx
            avcodec_free_context(&ptr)
            return false
        }

        var asbd = AudioStreamBasicDescription(
            mSampleRate: Float64(outAudioSampleRate),
            mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked,
            mBytesPerPacket: UInt32(outAudioChannels * 4),
            mFramesPerPacket: 1,
            mBytesPerFrame: UInt32(outAudioChannels * 4),
            mChannelsPerFrame: UInt32(outAudioChannels),
            mBitsPerChannel: 32,
            mReserved: 0
        )
        var desc: CMAudioFormatDescription?
        let status = CMAudioFormatDescriptionCreate(
            allocator: kCFAllocatorDefault,
            asbd: &asbd,
            layoutSize: 0,
            layout: nil,
            magicCookieSize: 0,
            magicCookie: nil,
            extensions: nil,
            formatDescriptionOut: &desc
        )
        guard status == noErr, let validDesc = desc else {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = ctx
            avcodec_free_context(&ptr)
            return false
        }

        audioDecCtx = ctx
        audioFormatDesc = validDesc
        hasValidAudioPts = false

        // Pre-warm resampler when container/codec already knows format; otherwise defer until first decoded `AVFrame`
        // so streams with initial `AV_SAMPLE_FMT_NONE` (common in MKV/MPEG-TS/TrueHD/HE-AAC) never fail prematurely (`[R13-CD-P1-1]`)!
        if ctx.pointee.sample_fmt.rawValue >= 0 && ctx.pointee.sample_rate > 0 {
            var layoutCopy = ctx.pointee.ch_layout
            let chCount = layoutCopy.nb_channels > 0 ? layoutCopy.nb_channels : outAudioChannels
            _ = withUnsafePointer(to: &layoutCopy) { layoutPtr in
                rebuildAudioResamplerIfNeeded(
                    sampleRate: ctx.pointee.sample_rate,
                    sampleFormat: ctx.pointee.sample_fmt.rawValue,
                    channelLayout: layoutPtr,
                    nbChannels: chCount
                )
            }
        }
        return true
    }

    private func closeAudioDecoder() {
        if let swr = swrCtx {
            var ptr: OpaquePointer? = swr
            swr_free(&ptr)
            swrCtx = nil
        }
        swrInputSampleRate = 0
        swrInputSampleFormat = -1
        swrInputChannels = 0
        if let ctx = audioDecCtx {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = ctx
            avcodec_free_context(&ptr)
            audioDecCtx = nil
        }
        audioFormatDesc = nil
    }

    private func openSubtitleDecoder(forStreamIndex streamIdx: Int32) -> Bool {
        closeSubtitleDecoder()
        guard let snap = streamSnapshots[streamIdx],
              let codec = avcodec_find_decoder(snap.codecpar.pointee.codec_id),
              let ctx = avcodec_alloc_context3(codec)
        else {
            return false
        }
        if avcodec_parameters_to_context(ctx, snap.codecpar) < 0 {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = ctx
            avcodec_free_context(&ptr)
            return false
        }
        if avcodec_open2(ctx, codec, nil) < 0 {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = ctx
            avcodec_free_context(&ptr)
            return false
        }
        subDecCtx = ctx
        return true
    }

    private func closeSubtitleDecoder() {
        if let ctx = subDecCtx {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = ctx
            avcodec_free_context(&ptr)
            subDecCtx = nil
        }
    }

    // MARK: - Video Packet Processing (Decode, Circuit-Breaker Fallback & Enqueue)

    private func processVideoPacket(
        _ pkt: UnsafeMutablePointer<AVPacket>,
        item: QueuedPacket,
        decodedFrame: UnsafeMutablePointer<AVFrame>
    ) {
        let isKeyframe = item.isKeyframe
        let ptsSec: Double = {
            if let p = item.ptsSec {
                return p
            }
            if lastSynthesizedVideoPtsSec >= 0 {
                return lastSynthesizedVideoPtsSec + videoFrameDurationSec
            }
            return initialPlaybackAnchorSec
        }()

        if isHeadless {
            lastSynthesizedVideoPtsSec = max(lastSynthesizedVideoPtsSec, ptsSec)
            recordEnqueuedTimestamp(max(0, ptsSec), isVideo: true)
            return
        }

        if awaitingKeyframeAfterReset && !isKeyframe {
            return
        }
        if isKeyframe {
            awaitingKeyframeAfterReset = false
        }

        cachePacketForGOPReplay(pkt, isKeyframe: isKeyframe)

        if activeVideoMode == .compressedDolbyVisionPassthrough {
            guard let rawPtr = pkt.pointee.data, pkt.pointee.size > 0, let formatDesc = videoFormatDesc else { return }
            let payloadData = Data(bytes: rawPtr, count: Int(pkt.pointee.size))

            // Synthesize strictly monotonic DTS <= PTS (NEVER clamp negative B-frame DTS to 0!)
            let safeDtsSec = synthesizeMonotonicDTS(rawDtsSec: item.dtsSec, ptsSec: ptsSec)
            let ok = enqueueCompressedVideoSample(
                payloadData,
                formatDescription: formatDesc,
                ptsSec: ptsSec,
                dtsSec: safeDtsSec,
                durSec: item.durSec,
                isKeyframe: isKeyframe
            )
            if !ok || displayLayer.status == .failed {
                passthroughFailures += 1
                if passthroughFailures >= 2 || !hasOutputAnyVideoFrameInMode {
                    fallbackVideoDecoderAtRuntime(decodedFrame: decodedFrame)
                }
                return
            }
            hasOutputAnyVideoFrameInMode = true
            clearGOPReplayCache()
            // Do NOT count `DoNotDisplay` pre-roll frames before `seekDisplayFloorSec` toward
            // `initialEnqueuedVideoFrames` or clock start (`[CD-04]`)!
            if ptsSec >= seekDisplayFloorSec - 0.025 {
                recordEnqueuedTimestamp(max(0, ptsSec), isVideo: true)
            }
            return
        }

        // Default `libavcodec` + VideoToolbox / Multi-Core CPU path (presentation-ordered CVPixelBuffer)
        guard let vCtx = videoDecCtx else { return }
        let sendRet = avcodec_send_packet(vCtx, pkt)
        if sendRet < 0 {
            consecutiveVideoSendFailures += 1
            if activeVideoMode == .libavcodecVideoToolbox && consecutiveVideoSendFailures >= 4 {
                fallbackVideoDecoderAtRuntime(decodedFrame: decodedFrame)
                return
            }
        } else {
            consecutiveVideoSendFailures = 0
        }

        let produced = drainDecodedVideoFrames(from: vCtx, streamTimeBase: videoTimeBase, frame: decodedFrame)
        if activeVideoMode == .libavcodecVideoToolbox && consecutiveImplicitSoftFrames >= 3 {
            // VideoToolbox silently fell back to single-threaded CPU frames (e.g. missing container pixFmt);
            // upgrade immediately to multi-core `thread_count = 0` software decoder (`[CD-04]`)!
            consecutiveImplicitSoftFrames = 0
            fallbackVideoDecoderAtRuntime(decodedFrame: decodedFrame)
            return
        }
        if produced > 0 {
            hasOutputAnyVideoFrameInMode = true
            packetsFedWithoutVideoOutput = 0
            clearGOPReplayCache()
        } else if activeVideoMode == .libavcodecVideoToolbox && !hasOutputAnyVideoFrameInMode {
            packetsFedWithoutVideoOutput += 1
            // If VideoToolbox accepts packets yet produces 0 frames after 40 packets (common on unsupported
            // profiles/monochrome/high10), trip circuit breaker to multi-core CPU software decoding!
            if packetsFedWithoutVideoOutput >= 40 {
                fallbackVideoDecoderAtRuntime(decodedFrame: decodedFrame)
            }
        }
    }

    private func synthesizeMonotonicDTS(rawDtsSec: Double?, ptsSec: Double) -> Double {
        var candidate = rawDtsSec ?? (ptsSec - videoFrameDurationSec)
        if candidate > ptsSec {
            candidate = ptsSec
        }
        if lastSynthesizedVideoDtsSec > -9.0 && candidate <= lastSynthesizedVideoDtsSec {
            candidate = min(ptsSec, lastSynthesizedVideoDtsSec + 0.0005)
        }
        lastSynthesizedVideoDtsSec = candidate
        return candidate
    }

    @discardableResult
    private func drainDecodedVideoFrames(
        from vCtx: UnsafeMutablePointer<AVCodecContext>,
        streamTimeBase tb: AVRational,
        frame: UnsafeMutablePointer<AVFrame>
    ) -> Int {
        let nopts = frama_ff_nopts_value()
        var producedCount = 0

        while avcodec_receive_frame(vCtx, frame) == 0 {
            defer { av_frame_unref(frame) }

            let bestPts = frame.pointee.best_effort_timestamp != nopts ? frame.pointee.best_effort_timestamp : frame.pointee.pts
            var ptsSec: Double
            if bestPts != nopts && tb.den > 0 {
                ptsSec = Double(bestPts) * Double(tb.num) / Double(tb.den) - baseStartSec
            } else if lastSynthesizedVideoPtsSec >= 0 {
                ptsSec = lastSynthesizedVideoPtsSec + videoFrameDurationSec
            } else {
                ptsSec = initialPlaybackAnchorSec
            }
            // Guarantee strictly non-negative, monotonic display order PTS
            if ptsSec < 0 { ptsSec = 0 }
            if lastSynthesizedVideoPtsSec >= 0 && ptsSec <= lastSynthesizedVideoPtsSec {
                ptsSec = lastSynthesizedVideoPtsSec + 0.001
            }
            lastSynthesizedVideoPtsSec = ptsSec

            let durSec: Double = {
                if frame.pointee.duration > 0 && tb.den > 0 {
                    return Double(frame.pointee.duration) * Double(tb.num) / Double(tb.den)
                }
                return videoFrameDurationSec
            }()

            // Drop pre-roll reference frames before exact Seek target cleanly (zero flash, zero macroblocking)
            if seekDisplayFloorSec > 0.05 && (ptsSec + durSec) < (seekDisplayFloorSec - 0.025) {
                continue
            }

            if isHeadless {
                producedCount += 1
                recordEnqueuedTimestamp(ptsSec, isVideo: true)
                continue
            }

            if let pixelBuffer = extractCVPixelBuffer(from: frame) {
                if activeVideoMode == .libavcodecVideoToolbox {
                    if frama_ff_frame_get_cvpixelbuffer(frame) == nil {
                        consecutiveImplicitSoftFrames += 1
                        if !reportedSoftwareFallbackLabel {
                            reportedSoftwareFallbackLabel = true
                            DispatchQueue.main.async { [weak self] in
                                guard let self, !self.isCancelled() else { return }
                                self.owner?.receiveWorkerHardwareDecoderChanged("FFmpeg Multi-Core CPU", generation: self.generation)
                            }
                        }
                    } else {
                        consecutiveImplicitSoftFrames = 0
                    }
                }
                attachColorAndHDRMetadata(to: pixelBuffer, frame: frame)
                if enqueueDecodedPixelBuffer(pixelBuffer, ptsSec: ptsSec, durSec: durSec) {
                    producedCount += 1
                    recordEnqueuedTimestamp(ptsSec, isVideo: true)
                }
            }
        }
        return producedCount
    }

    private func attachColorAndHDRMetadata(to pixelBuffer: CVPixelBuffer, frame: UnsafeMutablePointer<AVFrame>) {
        // Attach stream / frame color primaries, transfer function, YCbCr matrix (preserving BT.2020 PQ/HLG EDR!)
        let primaries = coreVideoPrimaries(frame.pointee.color_primaries) ?? videoColorMeta.primaries
        let transfer = coreVideoTransferFunction(frame.pointee.color_trc) ?? videoColorMeta.transfer
        let matrix = coreVideoYCbCrMatrix(frame.pointee.colorspace) ?? videoColorMeta.ycbcrMatrix

        if let primaries, CVBufferCopyAttachment(pixelBuffer, kCVImageBufferColorPrimariesKey, nil) == nil {
            CVBufferSetAttachment(pixelBuffer, kCVImageBufferColorPrimariesKey, primaries, .shouldPropagate)
        }
        if let transfer, CVBufferCopyAttachment(pixelBuffer, kCVImageBufferTransferFunctionKey, nil) == nil {
            CVBufferSetAttachment(pixelBuffer, kCVImageBufferTransferFunctionKey, transfer, .shouldPropagate)
        }
        if let matrix, CVBufferCopyAttachment(pixelBuffer, kCVImageBufferYCbCrMatrixKey, nil) == nil {
            CVBufferSetAttachment(pixelBuffer, kCVImageBufferYCbCrMatrixKey, matrix, .shouldPropagate)
        }
        // Always propagate container HDR10 mastering display (MDCV) & light level (CLLI) for accurate iPad EDR tone-mapping
        if let mdcv = videoColorMeta.mdcvData {
            CVBufferSetAttachment(pixelBuffer, kCVImageBufferMasteringDisplayColorVolumeKey, mdcv as CFData, .shouldPropagate)
        }
        if let clli = videoColorMeta.clliData {
            CVBufferSetAttachment(pixelBuffer, kCVImageBufferContentLightLevelInfoKey, clli as CFData, .shouldPropagate)
        }
        if videoColorMeta.sarNum > 0 && videoColorMeta.sarDen > 0 && videoColorMeta.sarNum != videoColorMeta.sarDen {
            let parDict: [CFString: Any] = [
                kCVImageBufferPixelAspectRatioHorizontalSpacingKey: Int(videoColorMeta.sarNum),
                kCVImageBufferPixelAspectRatioVerticalSpacingKey: Int(videoColorMeta.sarDen),
            ]
            CVBufferSetAttachment(pixelBuffer, kCVImageBufferPixelAspectRatioKey, parDict as CFDictionary, .shouldPropagate)
        }
    }

    @discardableResult
    private func enqueueCompressedVideoSample(
        _ payload: Data,
        formatDescription: CMVideoFormatDescription,
        ptsSec: Double,
        dtsSec: Double?,
        durSec: Double?,
        isKeyframe: Bool
    ) -> Bool {
        guard !payload.isEmpty else { return false }
        var blockBuffer: CMBlockBuffer?
        let createStatus = CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: payload.count,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: payload.count,
            flags: 0,
            blockBufferOut: &blockBuffer
        )
        guard createStatus == kCMBlockBufferNoErr, let block = blockBuffer else { return false }

        let replaceStatus = payload.withUnsafeBytes { rawBuf -> OSStatus in
            guard let base = rawBuf.baseAddress else { return -1 }
            return CMBlockBufferReplaceDataBytes(
                with: base,
                blockBuffer: block,
                offsetIntoDestination: 0,
                dataLength: payload.count
            )
        }
        guard replaceStatus == kCMBlockBufferNoErr else { return false }

        var timing = CMSampleTimingInfo(
            duration: durSec.map { CMTime(seconds: $0, preferredTimescale: 90_000) } ?? .invalid,
            presentationTimeStamp: CMTime(seconds: ptsSec, preferredTimescale: 90_000),
            decodeTimeStamp: dtsSec.map { CMTime(seconds: $0, preferredTimescale: 90_000) } ?? .invalid
        )
        var sampleSize = payload.count
        var sampleBuffer: CMSampleBuffer?
        let sbStatus = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: block,
            formatDescription: formatDescription,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 1,
            sampleSizeArray: &sampleSize,
            sampleBufferOut: &sampleBuffer
        )
        guard sbStatus == noErr, let sb = sampleBuffer else { return false }

        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0
        {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                Unmanaged.passUnretained(isKeyframe ? kCFBooleanFalse : kCFBooleanTrue).toOpaque()
            )
            if ptsSec < seekDisplayFloorSec - 0.025 {
                CFDictionarySetValue(
                    dict,
                    Unmanaged.passUnretained(kCMSampleAttachmentKey_DoNotDisplay).toOpaque(),
                    Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
                )
            }
        }

        if displayLayer.status == .failed {
            return false
        }
        displayLayer.enqueue(sb)
        return displayLayer.status != .failed
    }

    @discardableResult
    private func enqueueDecodedPixelBuffer(_ pixelBuffer: CVPixelBuffer, ptsSec: Double, durSec: Double?) -> Bool {
        var desc: CMVideoFormatDescription?
        guard CMVideoFormatDescriptionCreateForImageBuffer(
            allocator: kCFAllocatorDefault,
            imageBuffer: pixelBuffer,
            formatDescriptionOut: &desc
        ) == noErr, let formatDesc = desc else { return false }

        var timing = CMSampleTimingInfo(
            duration: durSec.map { CMTime(seconds: $0, preferredTimescale: 90_000) } ?? .invalid,
            presentationTimeStamp: CMTime(seconds: ptsSec, preferredTimescale: 90_000),
            decodeTimeStamp: .invalid
        )
        var sb: CMSampleBuffer?
        guard CMSampleBufferCreateReadyWithImageBuffer(
            allocator: kCFAllocatorDefault,
            imageBuffer: pixelBuffer,
            formatDescription: formatDesc,
            sampleTiming: &timing,
            sampleBufferOut: &sb
        ) == noErr, let sampleBuffer = sb else { return false }

        if displayLayer.status == .failed {
            displayLayer.flush()
        }
        displayLayer.enqueue(sampleBuffer)
        return displayLayer.status != .failed
    }

    // MARK: - Zero-Copy VT & Fast Native YUV (NV12 / P010 / Gray8) CVPixelBuffer Extraction

    private func extractCVPixelBuffer(from frame: UnsafeMutablePointer<AVFrame>) -> CVPixelBuffer? {
        // 1. Zero-copy Apple Silicon VideoToolbox hardware surface (NV12 or 10-bit P010 IOSurface!)
        if let rawVT = frama_ff_frame_get_cvpixelbuffer(frame) {
            return Unmanaged<CVPixelBuffer>.fromOpaque(rawVT).takeUnretainedValue()
        }

        let w = Int(frame.pointee.width)
        let h = Int(frame.pointee.height)
        guard w > 0, h > 0 else { return nil }

        let pixFmt = AVPixelFormat(rawValue: frame.pointee.format)

        // 2. Fast direct NV12 packing for 8-bit 4:2:0 YUV (VC-1 / MPEG-2 / MPEG-4 / VP8 / H.264 CPU)
        if pixFmt == AV_PIX_FMT_YUV420P || pixFmt == AV_PIX_FMT_YUVJ420P {
            if let nv12 = copyYUV420PToNV12(frame: frame, width: w, height: h, fullRange: pixFmt == AV_PIX_FMT_YUVJ420P) {
                return nv12
            }
        }

        // 3. Fast direct Gray8 -> NV12 (classic black & white 4:0:0 monochrome films like 12 Angry Men!)
        if pixFmt == AV_PIX_FMT_GRAY8 {
            if let grayNV12 = copyGray8ToNV12(frame: frame, width: w, height: h) {
                return grayNV12
            }
        }

        // 4. Fast direct 10-bit P010 packing for H.264 High 10-bit / HEVC Main10 CPU fallback (true 10-bit, zero banding!)
        if pixFmt == AV_PIX_FMT_YUV420P10LE {
            if let p010 = copyYUV420P10LEToP010(frame: frame, width: w, height: h) {
                return p010
            }
        }

        // 5. Universal swscale -> BGRA fallback (4:2:2, 4:4:4, 12-bit, RGB, paletted, etc.)
        if bgraPixelBufferPool == nil || bgraPoolSize != (w, h) {
            let attrs: [String: Any] = [
                kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_32BGRA),
                kCVPixelBufferWidthKey as String: w,
                kCVPixelBufferHeightKey as String: h,
                kCVPixelBufferIOSurfacePropertiesKey as String: [:],
            ]
            var pool: CVPixelBufferPool?
            if CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, attrs as CFDictionary, &pool) == kCVReturnSuccess {
                bgraPixelBufferPool = pool
                bgraPoolSize = (w, h)
            }
        }
        guard let pool = bgraPixelBufferPool else { return nil }
        var pbOut: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &pbOut) == kCVReturnSuccess,
              let pb = pbOut
        else { return nil }

        CVPixelBufferLockBaseAddress(pb, [])
        defer { CVPixelBufferUnlockBaseAddress(pb, []) }
        guard let base = CVPixelBufferGetBaseAddress(pb) else { return nil }
        let stride = Int32(CVPixelBufferGetBytesPerRow(pb))
        let res = frama_ff_frame_to_bgra(&swsCtx, frame, base.assumingMemoryBound(to: UInt8.self), stride)
        return res >= 0 ? pb : nil
    }

    private func acquireNV12Buffer(width: Int, height: Int, fullRange: Bool) -> CVPixelBuffer? {
        let fmt = fullRange ? kCVPixelFormatType_420YpCbCr8BiPlanarFullRange : kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        if nv12PixelBufferPool == nil || nv12PoolSize != (width, height, fullRange) {
            let attrs: [String: Any] = [
                kCVPixelBufferPixelFormatTypeKey as String: Int(fmt),
                kCVPixelBufferWidthKey as String: width,
                kCVPixelBufferHeightKey as String: height,
                kCVPixelBufferIOSurfacePropertiesKey as String: [:],
            ]
            var pool: CVPixelBufferPool?
            if CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, attrs as CFDictionary, &pool) == kCVReturnSuccess {
                nv12PixelBufferPool = pool
                nv12PoolSize = (width, height, fullRange)
            }
        }
        guard let pool = nv12PixelBufferPool else { return nil }
        var pb: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &pb) == kCVReturnSuccess else { return nil }
        return pb
    }

    private func copyYUV420PToNV12(
        frame: UnsafeMutablePointer<AVFrame>,
        width: Int,
        height: Int,
        fullRange: Bool
    ) -> CVPixelBuffer? {
        guard let srcY = frame.pointee.data.0,
              let srcU = frame.pointee.data.1,
              let srcV = frame.pointee.data.2,
              let pb = acquireNV12Buffer(width: width, height: height, fullRange: fullRange)
        else { return nil }

        CVPixelBufferLockBaseAddress(pb, [])
        defer { CVPixelBufferUnlockBaseAddress(pb, []) }

        guard let dstY = CVPixelBufferGetBaseAddressOfPlane(pb, 0)?.assumingMemoryBound(to: UInt8.self),
              let dstUV = CVPixelBufferGetBaseAddressOfPlane(pb, 1)?.assumingMemoryBound(to: UInt8.self)
        else { return nil }

        let srcYStride = Int(frame.pointee.linesize.0)
        let srcUStride = Int(frame.pointee.linesize.1)
        let srcVStride = Int(frame.pointee.linesize.2)
        let dstYStride = CVPixelBufferGetBytesPerRowOfPlane(pb, 0)
        let dstUVStride = CVPixelBufferGetBytesPerRowOfPlane(pb, 1)
        let chromaW = (width + 1) / 2
        let chromaH = (height + 1) / 2
        guard srcYStride >= width, srcUStride >= chromaW, srcVStride >= chromaW,
              dstYStride >= width, dstUVStride >= chromaW * 2
        else { return nil }

        for row in 0..<height {
            memcpy(dstY.advanced(by: row * dstYStride), srcY.advanced(by: row * srcYStride), width)
        }

        for row in 0..<chromaH {
            let uRow = srcU.advanced(by: row * srcUStride)
            let vRow = srcV.advanced(by: row * srcVStride)
            let uvRow = dstUV.advanced(by: row * dstUVStride)
            for col in 0..<chromaW {
                uvRow[col * 2] = uRow[col]
                uvRow[col * 2 + 1] = vRow[col]
            }
        }
        return pb
    }

    private func copyGray8ToNV12(
        frame: UnsafeMutablePointer<AVFrame>,
        width: Int,
        height: Int
    ) -> CVPixelBuffer? {
        guard let srcY = frame.pointee.data.0,
              let pb = acquireNV12Buffer(width: width, height: height, fullRange: videoColorMeta.fullRange)
        else { return nil }

        CVPixelBufferLockBaseAddress(pb, [])
        defer { CVPixelBufferUnlockBaseAddress(pb, []) }

        guard let dstY = CVPixelBufferGetBaseAddressOfPlane(pb, 0)?.assumingMemoryBound(to: UInt8.self),
              let dstUV = CVPixelBufferGetBaseAddressOfPlane(pb, 1)?.assumingMemoryBound(to: UInt8.self)
        else { return nil }

        let srcYStride = Int(frame.pointee.linesize.0)
        let dstYStride = CVPixelBufferGetBytesPerRowOfPlane(pb, 0)
        let dstUVStride = CVPixelBufferGetBytesPerRowOfPlane(pb, 1)
        guard srcYStride >= width, dstYStride >= width else { return nil }
        for row in 0..<height {
            memcpy(dstY.advanced(by: row * dstYStride), srcY.advanced(by: row * srcYStride), width)
        }
        let chromaH = (height + 1) / 2
        // Fill UV plane with 0x80 (neutral chroma = pure monochrome black & white, zero color tint!)
        memset(dstUV, 0x80, chromaH * dstUVStride)
        return pb
    }

    private func copyYUV420P10LEToP010(
        frame: UnsafeMutablePointer<AVFrame>,
        width: Int,
        height: Int
    ) -> CVPixelBuffer? {
        guard let srcY = frame.pointee.data.0,
              let srcU = frame.pointee.data.1,
              let srcV = frame.pointee.data.2
        else { return nil }

        if p010PixelBufferPool == nil || p010PoolSize != (width, height) {
            let fmt = videoColorMeta.fullRange
                ? kCVPixelFormatType_420YpCbCr10BiPlanarFullRange
                : kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
            let attrs: [String: Any] = [
                kCVPixelBufferPixelFormatTypeKey as String: Int(fmt),
                kCVPixelBufferWidthKey as String: width,
                kCVPixelBufferHeightKey as String: height,
                kCVPixelBufferIOSurfacePropertiesKey as String: [:],
            ]
            var pool: CVPixelBufferPool?
            if CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, attrs as CFDictionary, &pool) == kCVReturnSuccess {
                p010PixelBufferPool = pool
                p010PoolSize = (width, height)
            }
        }
        guard let pool = p010PixelBufferPool else { return nil }
        var pbOut: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &pbOut) == kCVReturnSuccess,
              let pb = pbOut
        else { return nil }

        CVPixelBufferLockBaseAddress(pb, [])
        defer { CVPixelBufferUnlockBaseAddress(pb, []) }

        guard let dstYBase = CVPixelBufferGetBaseAddressOfPlane(pb, 0)?.assumingMemoryBound(to: UInt8.self),
              let dstUVBase = CVPixelBufferGetBaseAddressOfPlane(pb, 1)?.assumingMemoryBound(to: UInt8.self)
        else { return nil }

        let srcYStride = Int(frame.pointee.linesize.0)
        let srcUStride = Int(frame.pointee.linesize.1)
        let srcVStride = Int(frame.pointee.linesize.2)
        let dstYStride = CVPixelBufferGetBytesPerRowOfPlane(pb, 0)
        let dstUVStride = CVPixelBufferGetBytesPerRowOfPlane(pb, 1)
        let chromaW = (width + 1) / 2
        let chromaH = (height + 1) / 2
        guard srcYStride >= width * 2, srcUStride >= chromaW * 2, srcVStride >= chromaW * 2,
              dstYStride >= width * 2, dstUVStride >= chromaW * 4
        else { return nil }

        // Alignment-safe little-endian P010 packing (`10-bit sample << 6` into MSBs)
        for row in 0..<height {
            let sY = srcY.advanced(by: row * srcYStride)
            let dY = dstYBase.advanced(by: row * dstYStride)
            for col in 0..<width {
                let off = col * 2
                let val = (UInt16(sY[off]) | (UInt16(sY[off + 1]) &<< 8)) &<< 6
                dY[off] = UInt8(truncatingIfNeeded: val)
                dY[off + 1] = UInt8(truncatingIfNeeded: val &>> 8)
            }
        }
        for row in 0..<chromaH {
            let sU = srcU.advanced(by: row * srcUStride)
            let sV = srcV.advanced(by: row * srcVStride)
            let dUV = dstUVBase.advanced(by: row * dstUVStride)
            for col in 0..<chromaW {
                let sOff = col * 2
                let dOff = col * 4
                let uVal = (UInt16(sU[sOff]) | (UInt16(sU[sOff + 1]) &<< 8)) &<< 6
                let vVal = (UInt16(sV[sOff]) | (UInt16(sV[sOff + 1]) &<< 8)) &<< 6
                dUV[dOff] = UInt8(truncatingIfNeeded: uVal)
                dUV[dOff + 1] = UInt8(truncatingIfNeeded: uVal &>> 8)
                dUV[dOff + 2] = UInt8(truncatingIfNeeded: vVal)
                dUV[dOff + 3] = UInt8(truncatingIfNeeded: vVal &>> 8)
            }
        }
        return pb
    }

    // MARK: - Audio & Subtitle Packet Processing

    private func processAudioPacket(_ pkt: UnsafeMutablePointer<AVPacket>, decodedFrame: UnsafeMutablePointer<AVFrame>) {
        guard let aCtx = audioDecCtx else { return }
        if avcodec_send_packet(aCtx, pkt) >= 0 {
            drainDecodedAudioFrames(from: aCtx, streamTimeBase: decodeAudioTimeBase, frame: decodedFrame)
        }
    }

    private func drainDecodedAudioFrames(
        from aCtx: UnsafeMutablePointer<AVCodecContext>,
        streamTimeBase tb: AVRational,
        frame: UnsafeMutablePointer<AVFrame>
    ) {
        guard let audioDesc = audioFormatDesc else { return }
        let nopts = frama_ff_nopts_value()

        while avcodec_receive_frame(aCtx, frame) == 0 {
            defer { av_frame_unref(frame) }

            let frameRate = frame.pointee.sample_rate > 0 ? frame.pointee.sample_rate : aCtx.pointee.sample_rate
            let frameFmt = frame.pointee.format >= 0 ? frame.pointee.format : aCtx.pointee.sample_fmt.rawValue
            var frameLayout = frame.pointee.ch_layout.nb_channels > 0 ? frame.pointee.ch_layout : aCtx.pointee.ch_layout
            let frameCh = frameLayout.nb_channels > 0 ? frameLayout.nb_channels : outAudioChannels
            let resamplerReady = withUnsafePointer(to: &frameLayout) { layoutPtr in
                rebuildAudioResamplerIfNeeded(
                    sampleRate: frameRate,
                    sampleFormat: frameFmt,
                    channelLayout: layoutPtr,
                    nbChannels: frameCh
                )
            }
            guard resamplerReady, let swr = swrCtx else { continue }

            let inRate = max(1, Int64(frameRate))
            let maxOutSamples = Int32(av_rescale_rnd(
                swr_get_delay(swr, inRate) + Int64(frame.pointee.nb_samples),
                Int64(outAudioSampleRate),
                inRate,
                AV_ROUND_UP
            )) + 64
            guard maxOutSamples > 0 else { continue }

            let byteCapacity = Int(maxOutSamples) * Int(outAudioChannels) * 4
            if audioScratchBuffer.count < byteCapacity {
                audioScratchBuffer = [UInt8](repeating: 0, count: byteCapacity)
            }

            let convertedSamples: Int32 = audioScratchBuffer.withUnsafeMutableBufferPointer { buf in
                guard let dst = buf.baseAddress else { return -1 }
                return frama_ff_swr_convert_frame(swr, frame, dst, maxOutSamples)
            }
            guard convertedSamples > 0 else { continue }

            let actualBytes = Int(convertedSamples) * Int(outAudioChannels) * 4
            let sampleDurationSec = Double(convertedSamples) / Double(outAudioSampleRate)

            let bestPts = frame.pointee.best_effort_timestamp != nopts ? frame.pointee.best_effort_timestamp : frame.pointee.pts
            let framePtsSec: Double
            if bestPts != nopts && tb.den > 0 {
                let rawSec = max(0, Double(bestPts) * Double(tb.num) / Double(tb.den) - baseStartSec)
                // Smooth sub-20ms container rounding jitter so audio renderer stays glitch-free
                if hasValidAudioPts && abs(rawSec - nextAudioPtsSec) < 0.020 {
                    framePtsSec = nextAudioPtsSec
                } else {
                    framePtsSec = rawSec
                }
                nextAudioPtsSec = framePtsSec + sampleDurationSec
                hasValidAudioPts = true
            } else if hasValidAudioPts {
                framePtsSec = nextAudioPtsSec
                nextAudioPtsSec += sampleDurationSec
            } else {
                framePtsSec = initialPlaybackAnchorSec
                nextAudioPtsSec = framePtsSec + sampleDurationSec
                hasValidAudioPts = true
            }

            if framePtsSec + sampleDurationSec < seekDisplayFloorSec - 0.02 {
                continue
            }

            if isHeadless {
                recordEnqueuedTimestamp(framePtsSec, isVideo: false)
                continue
            }

            stateLock.lock()
            let delayOffset = audioDelaySec
            stateLock.unlock()

            let presentationSec = max(0, framePtsSec + delayOffset)
            enqueueAudioPCM(
                byteCount: actualBytes,
                sampleCount: Int(convertedSamples),
                formatDescription: audioDesc,
                ptsSec: presentationSec
            )
            // Track backpressure watermark using actual enqueued presentation timestamp so negative delays never underrun (`[C-P2-01]`)!
            recordEnqueuedTimestamp(presentationSec, isVideo: false)
        }
    }

    private func enqueueAudioPCM(
        byteCount: Int,
        sampleCount: Int,
        formatDescription: CMAudioFormatDescription,
        ptsSec: Double
    ) {
        guard sampleCount > 0, byteCount > 0, byteCount <= audioScratchBuffer.count else { return }
        var blockBuffer: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: byteCount,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: byteCount,
            flags: 0,
            blockBufferOut: &blockBuffer
        ) == kCMBlockBufferNoErr, let block = blockBuffer else { return }

        let copyStatus = audioScratchBuffer.withUnsafeBytes { rawBuf -> OSStatus in
            guard let base = rawBuf.baseAddress else { return -1 }
            return CMBlockBufferReplaceDataBytes(
                with: base,
                blockBuffer: block,
                offsetIntoDestination: 0,
                dataLength: byteCount
            )
        }
        guard copyStatus == kCMBlockBufferNoErr else { return }

        let pts = CMTime(seconds: ptsSec, preferredTimescale: outAudioSampleRate)
        var sb: CMSampleBuffer?
        let sbStatus = CMAudioSampleBufferCreateReadyWithPacketDescriptions(
            allocator: kCFAllocatorDefault,
            dataBuffer: block,
            formatDescription: formatDescription,
            sampleCount: sampleCount,
            presentationTimeStamp: pts,
            packetDescriptions: nil,
            sampleBufferOut: &sb
        )
        guard sbStatus == noErr, let sampleBuffer = sb else { return }

        if audioRenderer.status == .failed {
            audioRenderer.flush()
        }
        audioRenderer.enqueue(sampleBuffer)
    }

    private func processSubtitlePacket(_ pkt: UnsafeMutablePointer<AVPacket>) {
        guard let sCtx = subDecCtx else { return }
        var subRes = FramaFFSubtitleResult()
        let ret = frama_ff_decode_subtitle(sCtx, pkt, &subRes)
        defer { frama_ff_free_subtitle_result(&subRes) }
        guard ret >= 0, subRes.got_sub != 0 else { return }

        let tb = decodeSubtitleTimeBase
        let nopts = frama_ff_nopts_value()
        let rawPts = pkt.pointee.pts != nopts ? pkt.pointee.pts : pkt.pointee.dts
        guard rawPts != nopts, tb.den > 0 else { return }

        let basePtsSec = max(0, Double(rawPts) * Double(tb.num) / Double(tb.den) - baseStartSec)
        let pktDurSec: Double = pkt.pointee.duration > 0
            ? Double(pkt.pointee.duration) * Double(tb.num) / Double(tb.den)
            : 4.0

        let startSec = max(0, basePtsSec + subRes.start_offset_sec)
        let hasExplicitEnd = subRes.end_offset_sec > subRes.start_offset_sec + 0.05 || pkt.pointee.duration > 0
        let endSec: Double = {
            if subRes.end_offset_sec > subRes.start_offset_sec + 0.05 {
                return basePtsSec + subRes.end_offset_sec
            }
            return startSec + max(0.8, min(12.0, pktDurSec))
        }()

        if let cText = subRes.text_utf8 {
            let rawText = String(cString: cText)
            let cleaned = Self.cleanEmbeddedSubtitleText(rawText)
            if !cleaned.isEmpty {
                let cue = FFmpegSampleBufferBackend.TextSubtitleCue(
                    startSec: startSec,
                    endSec: endSec,
                    text: cleaned
                )
                DispatchQueue.main.async { [weak self] in
                    guard let self, !self.isCancelled() else { return }
                    self.owner?.appendEmbeddedTextCue(cue, generation: self.generation)
                }
            }
        } else if subRes.is_bitmap != 0, let rgbaPtr = subRes.rgba_pixels, subRes.width > 0, subRes.height > 0 {
            let w = Int(subRes.width)
            let h = Int(subRes.height)
            let byteCount = w * h * 4
            let rgbaCopy = Data(bytes: rgbaPtr, count: byteCount)
            let cw = Double(subRes.canvas_w > 0 ? Int(subRes.canvas_w) : max(videoWidth, 1920))
            let ch = Double(subRes.canvas_h > 0 ? Int(subRes.canvas_h) : max(videoHeight, 1080))
            let normRect = CGRect(
                x: max(0, min(1, Double(subRes.x) / cw)),
                y: max(0, min(1, Double(subRes.y) / ch)),
                width: max(0.01, min(1, Double(w) / cw)),
                height: max(0.01, min(1, Double(h) / ch))
            )
            // Blu-ray PGS display sets often omit container duration and rely on a subsequent empty
            // clear-frame (`num_rects == 0`) to erase them. Mark open-ended with a 15s safety ceiling.
            let bitmapEndSec = hasExplicitEnd ? endSec : (startSec + 15.0)
            let bitmapOpenEnded = !hasExplicitEnd
            if let cgImg = Self.makeCGImageFromRGBA(rgbaCopy, width: w, height: h) {
                DispatchQueue.main.async { [weak self] in
                    guard let self, !self.isCancelled() else { return }
                    self.owner?.appendEmbeddedBitmapCue(
                        startSec: startSec,
                        endSec: bitmapEndSec,
                        cgImage: cgImg,
                        normalizedRect: normRect,
                        isOpenEnded: bitmapOpenEnded,
                        generation: self.generation
                    )
                }
            }
        } else {
            // `got_sub != 0 && text_utf8 == nil && is_bitmap == 0`: Blu-ray PGS empty clear display set (`num_rects == 0`).
            DispatchQueue.main.async { [weak self] in
                guard let self, !self.isCancelled() else { return }
                self.owner?.clearOpenEndedEmbeddedBitmapCues(at: startSec, generation: self.generation)
            }
        }
    }

    // MARK: - Control Commands & Atomic Demux/Decode Reset Coordination

    private func hasPendingDemuxCommands() -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return pendingSeekSec != nil || pendingAudioTrackSwitch != nil || pendingSubtitleTrackSwitch != nil
    }

    private func handlePendingDemuxControlCommands() {
        stateLock.lock()
        let seekReq = pendingSeekSec
        pendingSeekSec = nil
        let audioSwitch = pendingAudioTrackSwitch
        pendingAudioTrackSwitch = nil
        let subSwitch = pendingSubtitleTrackSwitch
        pendingSubtitleTrackSwitch = nil
        stateLock.unlock()

        if let subChoice = subSwitch {
            let newSubIdx: Int32 = subChoice.trackID.flatMap { subtitleStreamMap[$0] } ?? -1
            let changed = (newSubIdx != subtitleStreamIndex)
            subtitleStreamIndex = newSubIdx
            if let fmt = fmtCtx, newSubIdx >= 0, let s = fmt.pointee.streams?[Int(newSubIdx)] {
                subtitleTimeBase = s.pointee.time_base
            }
            queueCond.lock()
            subtitlePackets.clear()
            pendingDecodeSubtitleStreamIdx = .some(newSubIdx >= 0 ? newSubIdx : nil)
            queueCond.broadcast()
            queueCond.unlock()
            // Re-anchor demuxer immediately when enabling a new embedded subtitle stream so the user
            // doesn't wait up to 12s for prefetched packets to drain (`[C-P1-1]`)!
            if changed && newSubIdx >= 0 && seekReq == nil && audioSwitch == nil {
                performDemuxSeekLocked(to: subChoice.resumeAtSec, flushDecodeSide: true)
                return
            } else if subChoice.trackID != nil && seekReq == nil && audioSwitch == nil {
                DispatchQueue.main.async { [weak self] in
                    guard let self, !self.isCancelled() else { return }
                    self.owner?.recoverClockAfterNoOpTrackSwitch(generation: self.generation)
                }
            }
        }

        if let audioChoice = audioSwitch {
            if let targetIdx = audioStreamMap[audioChoice.trackID], targetIdx != audioStreamIndex {
                audioStreamIndex = targetIdx
                if let fmt = fmtCtx, let s = fmt.pointee.streams?[Int(targetIdx)] {
                    audioTimeBase = s.pointee.time_base
                }
                queueCond.lock()
                pendingDecodeAudioStreamIdx = targetIdx
                queueCond.unlock()
                performDemuxSeekLocked(to: audioChoice.resumeAtSec, flushDecodeSide: true)
                return
            } else if seekReq == nil {
                // Invalid track ID or already on `targetIdx`: restore synchronizer rate if MainActor pre-froze it (`[R11-CD-P1-02]`)!
                DispatchQueue.main.async { [weak self] in
                    guard let self, !self.isCancelled() else { return }
                    self.owner?.recoverClockAfterNoOpTrackSwitch(generation: self.generation)
                }
            }
        }

        if let targetSec = seekReq {
            performDemuxSeekLocked(to: targetSec, flushDecodeSide: true)
        }
    }

    private func performDemuxSeekLocked(to targetSec: Double, flushDecodeSide: Bool) {
        guard let fmt = fmtCtx else { return }
        let clamped = max(0, targetSec)
        let targetTs = Int64((clamped + baseStartSec) * Double(AV_TIME_BASE))

        _ = av_seek_frame(fmt, -1, targetTs, AVSEEK_FLAG_BACKWARD)

        queueCond.lock()
        videoPackets.clear()
        audioPackets.clear()
        subtitlePackets.clear()
        demuxReachedEOF = false
        currentSerial &+= 1
        if flushDecodeSide {
            pendingDecodeResetSerial = currentSerial
            pendingDecodeResetFloorSec = clamped
        } else {
            // Decode queue has not started yet on initial non-zero resume (`startPositionSec > 0.25s`):
            // synchronize `decodeSerial = currentSerial` so packets are NEVER silently dropped as stale (`[C9-P0-01]`)!
            decodeSerial = currentSerial
            seekDisplayFloorSec = clamped
            initialPlaybackAnchorSec = clamped
            awaitingKeyframeAfterReset = true
            lastEnqueuedVideoPtsSec = clamped
            lastEnqueuedAudioPtsSec = clamped
        }
        queueCond.broadcast()
        queueCond.unlock()

        stateLock.lock()
        clock.isSeeking = false
        clock.reachedEOF = false
        clock.queuesDrained = false
        clock.headlessCurrentSec = clamped
        clock.bufferedSec = clamped
        clock.maxEnqueuedSec = clamped
        if flushDecodeSide {
            clock.synchronizerStarted = false
        }
        stateLock.unlock()
    }

    private func applyPendingDecodeSideCommands() {
        queueCond.lock()
        let resetSerial = pendingDecodeResetSerial
        let resetFloor = pendingDecodeResetFloorSec
        pendingDecodeResetSerial = 0
        let newAudioIdx = pendingDecodeAudioStreamIdx
        pendingDecodeAudioStreamIdx = nil
        let newSubIdx = pendingDecodeSubtitleStreamIdx
        pendingDecodeSubtitleStreamIdx = nil
        queueCond.unlock()

        if let subChoice = newSubIdx {
            if let sIdx = subChoice {
                decodeSubtitleStreamIndex = sIdx
                if let snap = streamSnapshots[sIdx] {
                    decodeSubtitleTimeBase = snap.timeBase
                }
                _ = openSubtitleDecoder(forStreamIndex: sIdx)
            } else {
                decodeSubtitleStreamIndex = -1
                closeSubtitleDecoder()
            }
        }

        if let aIdx = newAudioIdx {
            let previousAudioIdx = decodeAudioStreamIndex
            if openAudioDecoder(forStreamIndex: aIdx) {
                decodeAudioStreamIndex = aIdx
                if let snap = streamSnapshots[aIdx] {
                    decodeAudioTimeBase = snap.timeBase
                }
            } else {
                // Never leave `decodeAudioStreamIndex >= 0` with `audioDecCtx == nil`, which would deadlock
                // synchronizer startup & rebuffer recovery (`[R13-CD-P1-1]`). Fall back to prior track or video-only!
                FramaLog.warning(FramaLog.player, "iOS FFmpeg: failed to open audio stream \(aIdx); restoring previous track or video-only")
                if previousAudioIdx >= 0 && previousAudioIdx != aIdx && openAudioDecoder(forStreamIndex: previousAudioIdx) {
                    decodeAudioStreamIndex = previousAudioIdx
                    if let snap = streamSnapshots[previousAudioIdx] {
                        decodeAudioTimeBase = snap.timeBase
                    }
                } else {
                    decodeAudioStreamIndex = -1
                    closeAudioDecoder()
                }
            }
        }

        if resetSerial != 0 {
            decodeSerial = resetSerial
            seekDisplayFloorSec = resetFloor
            initialPlaybackAnchorSec = resetFloor
            awaitingKeyframeAfterReset = true
            hasValidAudioPts = false
            lastSynthesizedVideoPtsSec = -1.0
            lastSynthesizedVideoDtsSec = -10.0
            lastEnqueuedVideoPtsSec = resetFloor
            lastEnqueuedAudioPtsSec = resetFloor
            synchronizerStarted = false
            isRebufferingPaused = false
            // Always clear `isRebufferingLocked` on seek / audio-track reset so a subsequent
            // pause -> play NEVER deadlocks waiting for a rebuffer recovery that already elapsed (`[C8-P1-1]`)!
            stateLock.lock()
            isRebufferingLocked = false
            stateLock.unlock()
            underrunStartTime = 0
            initialEnqueuedVideoFrames = 0
            initialEnqueuedAudioFrames = 0
            firstPlayableVideoPtsSec = nil
            firstPlayableAudioPtsSec = nil
            decodersFlushedForEOF = false
            clearGOPReplayCache()

            if let vCtx = videoDecCtx {
                avcodec_flush_buffers(vCtx)
            }
            if let aCtx = audioDecCtx {
                avcodec_flush_buffers(aCtx)
            }
            if let sCtx = subDecCtx {
                avcodec_flush_buffers(sCtx)
            }
            if !isHeadless {
                let cm = CMTime(seconds: resetFloor, preferredTimescale: 90_000)
                let expectedSerial = resetSerial
                displayLayer.flush()
                audioRenderer.flush()
                DispatchQueue.main.async { [weak self] in
                    // Reject stale seek clock anchors superseded by a newer rapid scrub (`[C-P1-1]`)!
                    guard let self, !self.isCancelled(), self.isLatestSerial(expectedSerial) else { return }
                    self.synchronizer.setRate(0.0, time: cm)
                }
            }
        }
    }

    private func recordEnqueuedTimestamp(_ ptsSec: Double, isVideo: Bool) {
        if isVideo {
            initialEnqueuedVideoFrames += 1
            if firstPlayableVideoPtsSec == nil {
                firstPlayableVideoPtsSec = ptsSec
            }
            if ptsSec > lastEnqueuedVideoPtsSec {
                lastEnqueuedVideoPtsSec = ptsSec
            }
        } else {
            initialEnqueuedAudioFrames += 1
            if firstPlayableAudioPtsSec == nil {
                firstPlayableAudioPtsSec = ptsSec
            }
            if ptsSec > lastEnqueuedAudioPtsSec {
                lastEnqueuedAudioPtsSec = ptsSec
            }
        }
        stateLock.lock()
        if isVideo {
            clock.enqueuedVideoFrames += 1
        }
        if ptsSec > clock.maxEnqueuedSec {
            clock.maxEnqueuedSec = ptsSec
        }
        if ptsSec > clock.bufferedSec {
            clock.bufferedSec = ptsSec
        }
        stateLock.unlock()
    }

    private func startSynchronizerIfReady(
        force: Bool,
        queuedVideoSec: Double,
        queuedAudioSec: Double,
        isEOF: Bool
    ) {
        guard !synchronizerStarted else { return }
        stateLock.lock()
        let skipVideo = isAudioOnly
        stateLock.unlock()

        let needVideo = (videoStreamIndex >= 0) && !skipVideo
        let needAudio = (decodeAudioStreamIndex >= 0) && (audioDecCtx != nil)

        let videoEnqueuedLead = max(0, lastEnqueuedVideoPtsSec - (firstPlayableVideoPtsSec ?? initialPlaybackAnchorSec))
        let audioEnqueuedLead = max(0, lastEnqueuedAudioPtsSec - (firstPlayableAudioPtsSec ?? initialPlaybackAnchorSec))

        let videoReady = !needVideo
            || (initialEnqueuedVideoFrames >= 2 && (isEOF || isHeadless || (videoEnqueuedLead + queuedVideoSec) >= Self.startupPrebufferSec || initialEnqueuedVideoFrames >= 12))
        let audioReady = !needAudio
            || (initialEnqueuedAudioFrames >= 2 && (isEOF || isHeadless || (audioEnqueuedLead + queuedAudioSec) >= Self.startupPrebufferSec || initialEnqueuedAudioFrames >= 16))

        guard force || (videoReady && audioReady) else { return }

        synchronizerStarted = true
        stateLock.lock()
        clock.synchronizerStarted = true
        stateLock.unlock()

        guard !isHeadless else { return }

        // Anchor synchronizer to the true first playable frame timestamp so streams with non-zero initial
        // PTS (e.g. TS/M2TS or remuxed MKV starting at >0.5s) never sit on a black screen waiting for the clock!
        let actualFirstPts: Double? = {
            if let v = firstPlayableVideoPtsSec, let a = firstPlayableAudioPtsSec {
                return min(v, a)
            }
            return firstPlayableVideoPtsSec ?? firstPlayableAudioPtsSec
        }()
        let anchorSec: Double
        if let first = actualFirstPts, abs(first - initialPlaybackAnchorSec) > 0.35 && initialPlaybackAnchorSec < 0.25 {
            anchorSec = first
        } else {
            anchorSec = initialPlaybackAnchorSec
        }

        let anchorCM = CMTime(seconds: anchorSec, preferredTimescale: 90_000)
        let expectedSerial = decodeSerial
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            // Re-read authoritative `isPlaying`, `playbackSpeed` & serial under lock (`[C-P1-06, C-P1-1]`)!
            self.stateLock.lock()
            let nowCancelled = self.cancelled
            let liveShouldPlay = self.isPlaying
            let liveSpeed = self.playbackSpeed
            self.stateLock.unlock()
            guard !nowCancelled, self.isLatestSerial(expectedSerial) else { return }
            self.synchronizer.setRate(liveShouldPlay ? Float(liveSpeed) : 0.0, time: anchorCM)
            self.owner?.receiveWorkerState(liveShouldPlay ? .playing : .paused, generation: self.generation)
        }
    }

    private func flushDecodersAtEOF(decodedFrame: UnsafeMutablePointer<AVFrame>) {
        if let vCtx = videoDecCtx {
            _ = avcodec_send_packet(vCtx, nil)
            drainDecodedVideoFrames(from: vCtx, streamTimeBase: videoTimeBase, frame: decodedFrame)
        }
        if let aCtx = audioDecCtx {
            _ = avcodec_send_packet(aCtx, nil)
            drainDecodedAudioFrames(from: aCtx, streamTimeBase: decodeAudioTimeBase, frame: decodedFrame)
        }
    }

    private func freeStreamSnapshots() {
        for (_, snap) in streamSnapshots {
            var p: UnsafeMutablePointer<AVCodecParameters>? = snap.codecpar
            avcodec_parameters_free(&p)
        }
        streamSnapshots.removeAll(keepingCapacity: false)
    }

    private func cleanupAllResources() {
        queueCond.lock()
        videoPackets.clear()
        audioPackets.clear()
        subtitlePackets.clear()
        queueCond.unlock()

        clearGOPReplayCache()
        closeAudioDecoder()
        closeSubtitleDecoder()
        freeStreamSnapshots()
        if let vCtx = videoDecCtx {
            var ptr: UnsafeMutablePointer<AVCodecContext>? = vCtx
            avcodec_free_context(&ptr)
            videoDecCtx = nil
        }
        if let sws = swsCtx {
            sws_freeContext(sws)
            swsCtx = nil
        }
        nv12PixelBufferPool = nil
        p010PixelBufferPool = nil
        bgraPixelBufferPool = nil
        videoFormatDesc = nil
        if let fmt = fmtCtx {
            var ptr: UnsafeMutablePointer<AVFormatContext>? = fmt
            avformat_close_input(&ptr)
            fmtCtx = nil
            onHandleDelta?(-1)
        }
    }

    // MARK: - Helpers & Metadata Formatters

    private func isAnnexBBuffer(_ data: Data) -> Bool {
        guard data.count >= 4 else { return false }
        if data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x01 { return true }
        if data[0] == 0x00 && data[1] == 0x00 && data[2] == 0x00 && data[3] == 0x01 { return true }
        return false
    }

    private func formatFFmpegError(_ code: Int32) -> String {
        var buf = [CChar](repeating: 0, count: 256)
        frama_ff_err_string(code, &buf, buf.count)
        return String(cString: buf)
    }

    /// When opening a local loopback `frama-proxy` URL (`http://127.0.0.1:<port>/r/{token}`) fails with
    /// HTTP 4XX/5XX, FFmpeg's `av_strerror` drops the status code and body. Probe ONLY `127.0.0.1` with
    /// a tiny `Range: bytes=0-0` request to surface the exact redacted relay/upstream status & reason.
    private func probeLoopbackFailureDetailIfApplicable() -> String? {
        guard !isCancelled(),
              !isHeadless,
              !request.streamURL.isFileURL,
              request.streamURL.scheme?.lowercased() == "http",
              request.streamURL.host == "127.0.0.1"
        else {
            return nil
        }
        var req = URLRequest(url: request.streamURL)
        req.httpMethod = "GET"
        req.timeoutInterval = 4.0
        req.setValue("bytes=0-0", forHTTPHeaderField: "Range")

        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 4.0
        cfg.httpCookieAcceptPolicy = .never
        cfg.httpShouldSetCookies = false
        let session = URLSession(configuration: cfg)
        defer { session.invalidateAndCancel() }

        let sem = DispatchSemaphore(value: 0)
        let detailLock = NSLock()
        var capturedDetail: String?
        let task = session.dataTask(with: req) { data, response, error in
            defer { sem.signal() }
            let resolved: String?
            if let http = response as? HTTPURLResponse {
                let code = http.statusCode
                let rawBody = data.flatMap { String(data: $0.prefix(200), encoding: .utf8) }?
                    .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                let cleanBody = FramaRedactor.redactText(
                    rawBody.replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
                )
                if !cleanBody.isEmpty && !cleanBody.lowercased().hasPrefix("<html") && !cleanBody.lowercased().hasPrefix("<!doctype") {
                    resolved = "HTTP \(code): \(String(cleanBody.prefix(140)))"
                } else {
                    resolved = "HTTP \(code)"
                }
            } else if let error {
                resolved = FramaRedactor.redactText(error.localizedDescription)
            } else {
                resolved = nil
            }
            detailLock.lock()
            capturedDetail = resolved
            detailLock.unlock()
        }
        // Register probe handles under `stateLock` so `cancel()` aborts the wait in < 20ms (`[C-P1-06]`)!
        stateLock.lock()
        if cancelled {
            stateLock.unlock()
            return nil
        }
        activeProbeTask = task
        activeProbeSemaphore = sem
        stateLock.unlock()

        task.resume()
        _ = sem.wait(timeout: .now() + 4.5)

        stateLock.lock()
        activeProbeTask = nil
        activeProbeSemaphore = nil
        stateLock.unlock()
        guard !isCancelled() else { return nil }
        detailLock.lock()
        let finalDetail = capturedDetail
        detailLock.unlock()
        return finalDetail
    }

    private func streamDictString(_ stream: UnsafeMutablePointer<AVStream>, key: String) -> String? {
        key.withCString { cKey in
            guard let ptr = frama_ff_stream_dict_get(stream, cKey) else { return nil }
            let val = String(cString: ptr).trimmingCharacters(in: .whitespacesAndNewlines)
            return val.isEmpty ? nil : val
        }
    }

    private func codecShortName(_ cid: AVCodecID) -> String {
        if let namePtr = avcodec_get_name(cid) {
            return String(cString: namePtr).uppercased()
        }
        return "UNKNOWN"
    }

    private func pixelFormatName(_ pixFmt: Int32) -> String {
        if let namePtr = av_get_pix_fmt_name(AVPixelFormat(rawValue: pixFmt)) {
            return String(cString: namePtr)
        }
        return ""
    }

    private func resolvedTrackTitle(
        rawTitle: String?,
        language: String?,
        codec: String,
        channels: Int?,
        fallbackPrefix: String,
        index: Int
    ) -> String {
        if let rawTitle, !rawTitle.isEmpty {
            return rawTitle
        }
        var parts: [String] = []
        if let language, !language.isEmpty {
            parts.append(language.uppercased())
        } else {
            parts.append("\(fallbackPrefix) #\(index)")
        }
        if !codec.isEmpty {
            parts.append(codec)
        }
        if let channels, channels > 0 {
            parts.append(channels >= 6 ? "\(channels - 1).1" : "\(channels).0")
        }
        return parts.joined(separator: " · ")
    }

    private func colorPrimariesName(_ p: AVColorPrimaries) -> String {
        switch p {
        case AVCOL_PRI_BT2020: return "BT.2020"
        case AVCOL_PRI_SMPTE432, AVCOL_PRI_SMPTE431: return "Display P3"
        case AVCOL_PRI_BT709: return "BT.709"
        default: return ""
        }
    }

    private func colorTransferName(_ t: AVColorTransferCharacteristic) -> String {
        switch t {
        case AVCOL_TRC_SMPTE2084: return "SMPTE ST 2084 (PQ)"
        case AVCOL_TRC_ARIB_STD_B67: return "ARIB STD-B67 (HLG)"
        case AVCOL_TRC_BT709: return "BT.709"
        default: return ""
        }
    }

    private func coreVideoPrimaries(_ p: AVColorPrimaries) -> CFString? {
        switch p {
        case AVCOL_PRI_BT2020: return kCMFormatDescriptionColorPrimaries_ITU_R_2020
        case AVCOL_PRI_SMPTE432: return kCMFormatDescriptionColorPrimaries_P3_D65
        case AVCOL_PRI_BT709: return kCMFormatDescriptionColorPrimaries_ITU_R_709_2
        default: return nil
        }
    }

    private func coreVideoTransferFunction(_ t: AVColorTransferCharacteristic) -> CFString? {
        switch t {
        case AVCOL_TRC_SMPTE2084: return kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ
        case AVCOL_TRC_ARIB_STD_B67: return kCMFormatDescriptionTransferFunction_ITU_R_2100_HLG
        case AVCOL_TRC_BT709: return kCMFormatDescriptionTransferFunction_ITU_R_709_2
        default: return nil
        }
    }

    private func coreVideoYCbCrMatrix(_ m: AVColorSpace) -> CFString? {
        switch m {
        case AVCOL_SPC_BT2020_NCL, AVCOL_SPC_BT2020_CL: return kCMFormatDescriptionYCbCrMatrix_ITU_R_2020
        case AVCOL_SPC_BT709: return kCMFormatDescriptionYCbCrMatrix_ITU_R_709_2
        case AVCOL_SPC_SMPTE170M, AVCOL_SPC_BT470BG: return kCMFormatDescriptionYCbCrMatrix_ITU_R_601_4
        default: return nil
        }
    }

    private static func cleanEmbeddedSubtitleText(_ raw: String) -> String {
        let lines = raw.components(separatedBy: .newlines)
        var cleanedLines: [String] = []
        for line in lines {
            var body = line.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !body.isEmpty else { continue }
            if body.hasPrefix("Dialogue:") {
                let parts = body.split(separator: ",", maxSplits: 9, omittingEmptySubsequences: false)
                if parts.count >= 10 {
                    body = String(parts[9])
                }
            } else {
                let parts = body.split(separator: ",", maxSplits: 8, omittingEmptySubsequences: false)
                if parts.count >= 9, Int(parts[0].trimmingCharacters(in: .whitespaces)) != nil {
                    body = String(parts[8])
                }
            }
            // Strip ASS vector drawing command blocks (`{\p1}...{\p0}` / `{\p2}...`) so raw coordinates never print (`[C-P2-02]`)
            body = body.replacingOccurrences(
                of: #"\{[^}]*\\p[1-9][^}]*\}.*?(?:\{[^}]*\\p0[^}]*\}|$)"#,
                with: "",
                options: .regularExpression
            )
            body = body.replacingOccurrences(of: #"\{[^}]*\}"#, with: "", options: .regularExpression)
            body = body.replacingOccurrences(of: #"<[^>]+>"#, with: "", options: .regularExpression)
            body = body.replacingOccurrences(of: "\\N", with: "\n")
                .replacingOccurrences(of: "\\n", with: "\n")
                .replacingOccurrences(of: "\\h", with: " ")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if !body.isEmpty {
                cleanedLines.append(body)
            }
        }
        return cleanedLines.joined(separator: "\n")
    }

    private static func makeCGImageFromRGBA(_ rgba: Data, width: Int, height: Int) -> CGImage? {
        guard width > 0, height > 0, rgba.count >= width * height * 4 else { return nil }
        guard let provider = CGDataProvider(data: rgba as CFData) else { return nil }
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo(rawValue: CGImageAlphaInfo.last.rawValue)
        return CGImage(
            width: width,
            height: height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: bitmapInfo,
            provider: provider,
            decode: nil,
            shouldInterpolate: true,
            intent: .defaultIntent
        )
    }
}
#endif
