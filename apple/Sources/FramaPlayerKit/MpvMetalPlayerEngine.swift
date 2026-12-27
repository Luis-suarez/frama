import AVFoundation
import AVKit
import Foundation
import FramaCoreKit
import Metal
import QuartzCore

#if os(macOS)
import AppKit
import FramaMpvDynamic
#elseif os(iOS)
import FramaFFmpegDynamic
#endif

private extension RememberedTrackSelection {
    var hasAudioPreference: Bool {
        audioTrackIndex != nil || (audioLanguage?.isEmpty == false) || (audioLabel?.isEmpty == false)
    }

    var hasSubtitlePreference: Bool {
        subtitleMode != nil || subtitleTrackIndex != nil || (subtitleLanguage?.isEmpty == false) || (subtitleLabel?.isEmpty == false)
    }

    var subtitleOff: Bool {
        subtitleMode?.lowercased() == "off"
    }
}

private final class AtomicHandleCounter: @unchecked Sendable {
    static let shared = AtomicHandleCounter()
    private let lock = NSLock()
    private var count: Int = 0

    var current: Int {
        lock.lock()
        defer { lock.unlock() }
        return count
    }

    func adjust(_ delta: Int) {
        lock.lock()
        count += delta
        lock.unlock()
    }
}

/// Unified native hardware cinema player engine:
/// - **macOS**: Dynamically links replaceable `FramaMpvDynamic.framework` (`MH_DYLIB` in `Contents/Frameworks/`,
///   zero static LGPL code inside `FramaMac`), driving `VideoToolbox` + `MoltenVK/Metal EDR` + `libass`.
/// - **iOS / iPadOS (App Store Pure LGPL-2.1)**: Dynamically links `FramaFFmpegDynamic.framework`
///   (pure LGPL-2.1 FFmpeg 7.1, ZERO GPL, ZERO LGPL-3.0 `gmp`/`nettle`/`gnutls`, ZERO external TLS) paired with
///   Apple native `AVSampleBufferDisplayLayer` (VideoToolbox hardware HDR10/HLG/Dolby Vision EDR + universal PiP)
///   and `AVSampleBufferAudioRenderer` (DTS/TrueHD/EAC3/AAC/FLAC + pitch-preserved speed).
/// - **tvOS Stub**: Pure Apple `AVFoundation` fallback until dedicated tvOS hardware validation.
/// - **Memory & Pointer Safety**:
///   1. Owns persistent display layers (`renderMetalLayer` / `sampleBufferDisplayLayer`) whose memory addresses
///      outlive decoder handles, eliminating dangling pointers across view attachment / rotation / SwiftUI rebuilds.
///   2. Releases all C handles strictly off `@MainActor` with atomic interrupt flags and generation guards.
@MainActor
public final class MpvMetalPlayerEngine: ObservableObject {
    public nonisolated static var liveHandleCount: Int {
        AtomicHandleCounter.shared.current
    }

    private nonisolated static func adjustLiveHandleCount(_ delta: Int) {
        AtomicHandleCounter.shared.adjust(delta)
    }

    public nonisolated static func verifyLGPLCompliance() -> (isClean: Bool, buildConfiguration: String) {
        #if os(macOS)
        guard let cStr = avutil_configuration() else {
            return (false, "<unavailable>")
        }
        let config = String(cString: cStr)
        let lower = config.lowercased()
        let bannedSuffixes = ["gpl", "nonfree", "libx264", "libx265", "libxvid"]
        let hasForbiddenFlag = bannedSuffixes.contains { suffix in
            lower.contains(["-", "-enable-", suffix].joined())
        }
        return (!hasForbiddenFlag, config)
        #elseif os(iOS)
        return FFmpegSampleBufferBackend.verifyLGPL21Compliance()
        #else
        return (true, "apple-avfoundation-tvos-clean --enable-videotoolbox")
        #endif
    }

    // MARK: - Published Native Transport State

    @Published public private(set) var state: FramaPlaybackState = .idle
    @Published public private(set) var currentTimeSec: Double = 0
    @Published public private(set) var durationSec: Double = 0
    @Published public private(set) var bufferedTimeSec: Double = 0
    @Published public private(set) var playbackSpeed: Double = 1.0
    @Published public private(set) var isTemporaryHold2x: Bool = false
    #if os(macOS)
    @Published public private(set) var volumePercent: Double = 85
    #else
    @Published public private(set) var volumePercent: Double = 100
    #endif
    @Published public private(set) var isMuted: Bool = false
    @Published public private(set) var audioDelayMs: Int = 0
    @Published public private(set) var subtitleDelaySec: Double = 0.0
    @Published public private(set) var subtitleScale: Double = 1.0
    @Published public private(set) var subtitleBackdropBoxEnabled: Bool = false
    @Published public private(set) var toneMappingMode: FramaToneMappingMode = .edr
    @Published public private(set) var aspectMode: FramaAspectMode = .fit
    @Published public private(set) var isAudioOnlyBackground: Bool = false
    @Published public private(set) var canEnterSystemPiPOnDemand: Bool = false
    @Published public private(set) var audioTracks: [FramaPlayerTrack] = []
    @Published public private(set) var subtitleTracks: [FramaPlayerTrack] = []
    @Published public private(set) var chapters: [FramaChapterMarker] = []
    @Published public private(set) var selectedAudioTrackID: Int?
    @Published public private(set) var selectedSubtitleTrackID: Int? // 0 = explicitly disabled
    @Published public private(set) var currentSubtitleText: String = ""
    @Published public private(set) var currentSubtitleBitmap: FramaSubtitleBitmapCue?
    @Published public private(set) var diagnostics = FramaRealtimeDiagnostics()

    /// Returns `true` when the active subtitle track is a graphical bitmap format (Blu-ray PGS, DVD VobSub,
    /// DVB, XSUB) whose rendered imagery lives solely inside `libmpv` / bitmap overlay and has no `sub-text`
    /// cues — prevents macOS mini-window single-line overlay from suppressing bitmap subtitles (`[B-P1-02]`)!
    public var isSelectedSubtitleBitmapTrack: Bool {
        if currentSubtitleBitmap != nil { return true }
        guard let sid = selectedSubtitleTrackID, sid > 0,
              let track = subtitleTracks.first(where: { $0.mpvTrackID == sid }),
              let rawCodec = track.codec?.lowercased()
        else {
            return false
        }
        return rawCodec.contains("pgs")
            || rawCodec.contains("dvd_subtitle")
            || rawCodec.contains("vobsub")
            || rawCodec.contains("dvb_subtitle")
            || rawCodec.contains("xsub")
    }

    /// Persistent engine-owned display layers (`CAMetalLayer` on macOS, `AVSampleBufferDisplayLayer` on iOS/iPadOS,
    /// `AVPlayer` for macOS PiP / tvOS), eliminating dangling layer handles across SwiftUI view reconstructions.
    public let renderMetalLayer = CAMetalLayer()
    public let sampleBufferDisplayLayer = AVSampleBufferDisplayLayer()
    public let pipCompanionPlayer = AVPlayer()
    public let sleepPreventer = DisplaySleepPreventer()
    public let isHeadless: Bool

    public var sampleBufferPiPDelegate: AVPictureInPictureSampleBufferPlaybackDelegate? {
        #if os(iOS)
        return iosFFmpegBackend
        #else
        return nil
        #endif
    }

    public func attachPiPControllerForInvalidation(_ controller: NativePictureInPictureController) {
        #if os(iOS)
        iosFFmpegBackend?.pipControllerForInvalidation = controller
        #endif
    }

    public var onPlaybackEnded: (@MainActor () -> Void)?
    public var onPositionMilestone: (@MainActor (Double, Bool) -> Void)?
    public var onFrequentTimeUpdate: (@MainActor (Double) -> Void)?
    public var onUserSeeked: (@MainActor (Double) -> Void)?
    public var onTrackSelectionChanged: (@MainActor (Int?, Int?) -> Void)?

    // MARK: - Internal Engine Handles

    private enum MacPlaybackOwner {
        case mpv
        case handingOff
        case avPictureInPicture
    }

    private var isShuttingDown = false
    private var speedBeforeTemporaryHold: Double = 1.0
    private var lastMilestoneReportAt: Date = .distantPast
    private var lastFrequentUpdateAt: Date = .distantPast
    private var localMountedSubtitles: [URL] = []
    private var stagedTempSubtitleFiles: [URL] = []
    private var externalCueTable: [Int: [(start: Double, end: Double, text: String)]] = [:]
    private var nextSyntheticSubtitleTrackID: Int = 1000
    private var controlsOverlayVisible: Bool = true
    private var lastSubtitleViewportHeightPt: Double = 900
    private var lastSubtitleBottomClearancePt: Double = 168
    private var activeMediaRequest: FramaMediaLoadRequest?
    private var macPlaybackOwner: MacPlaybackOwner = .mpv
    private var pipHandoffGeneration: UInt64 = 0
    private var desiredPlayIntentDuringPiPHandoff: Bool = true
    private var latestDesiredSeekDuringPiPHandoff: Double?
    private var macPiPMediaSelectionGeneration: UInt64 = 0
    private var macPiPMediaSelectionTask: Task<Void, Never>?
    private var inspectorTrailingDrawerPt: Double = 0
    private var screenshotSequenceCounter: UInt64 = 0
    private var lastProgrammaticVolumeChangeAt: Date = .distantPast
    private var pendingRememberedSelection: RememberedTrackSelection?
    private var pendingTeardownTask: Task<Void, Never>?
    private var pendingTeardownSequence: UInt64 = 0
    private var _loopbackSubtitleSession: URLSession?
    private var loopbackSubtitleSession: URLSession {
        if let existing = _loopbackSubtitleSession {
            return existing
        }
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 15
        cfg.httpCookieAcceptPolicy = .never
        cfg.httpShouldSetCookies = false
        let created = URLSession(configuration: cfg)
        _loopbackSubtitleSession = created
        return created
    }

    #if os(macOS)
    private var mpvHandle: OpaquePointer?
    private var retainedWakeupPtr: UnsafeMutableRawPointer?
    private var mpvLoadGeneration: UInt64 = 0
    private var queuedMpvLoadGenerations: [UInt64] = []
    private var mpvGenerationByPlaylistEntryID: [Int64: UInt64] = [:]
    private var activeMpvFileGeneration: UInt64 = 0
    private var pendingExternalSubtitles: [(generation: UInt64, label: String, language: String?, url: URL, shouldSelect: Bool)] = []
    private var geometryRefreshTask: Task<Void, Never>?
    private var deferredLoadRequestAfterTeardown: (token: UInt64, request: FramaMediaLoadRequest)?
    private var deferredLoadSequence: UInt64 = 0
    private var deferredPauseIntentDuringTeardown: Bool = false
    private var deferredLocalSubtitlesAfterTeardown: [(label: String, url: URL)] = []
    private var macPiPTimeObserver: Any?
    private var macPiPEndObserver: NSObjectProtocol?
    private var macPiPTimeControlObservation: NSKeyValueObservation?

    private final class WakeupBridgeBox: @unchecked Sendable {
        let lock = NSLock()
        weak var engine: MpvMetalPlayerEngine?
        var cancelled = false

        init(engine: MpvMetalPlayerEngine) {
            self.engine = engine
        }

        func cancelAndDetach() {
            lock.lock()
            cancelled = true
            engine = nil
            lock.unlock()
        }
    }
    #elseif os(iOS)
    private var iosFFmpegBackend: FFmpegSampleBufferBackend?
    private var iosLoadGeneration: UInt64 = 0
    private var avOutputVolumeObservation: NSKeyValueObservation?
    private var externalSubtitleLoadTask: Task<Void, Never>?
    private var iosEmbeddedSubtitleTracks: [FramaPlayerTrack] = []
    private var avExternalTracks: [FramaPlayerTrack] = []
    #else
    private var avLoadGeneration: UInt64 = 0
    private var avTimeObserver: Any?
    private var avEndObserver: NSObjectProtocol?
    private var avFailedObserver: NSObjectProtocol?
    private var avStatusObservation: NSKeyValueObservation?
    private var avTimeControlObservation: NSKeyValueObservation?
    private var externalSubtitleLoadTask: Task<Void, Never>?
    private var avAudibleOptionsByID: [Int: (AVMediaSelectionGroup, AVMediaSelectionOption)] = [:]
    private var avLegibleOptionsByID: [Int: (AVMediaSelectionGroup, AVMediaSelectionOption)] = [:]
    private var avExternalTracks: [FramaPlayerTrack] = []
    #endif

    public init(headless: Bool = false) {
        self.isHeadless = headless
        renderMetalLayer.device = MTLCreateSystemDefaultDevice()
        renderMetalLayer.framebufferOnly = true
        renderMetalLayer.backgroundColor = CGColor(red: 0, green: 0, blue: 0, alpha: 1)
        renderMetalLayer.frame = CGRect(x: 0, y: 0, width: 1280, height: 720)
        configureMetalLayerColorspace(for: .edr)

        let compliance = Self.verifyLGPLCompliance()
        self.diagnostics.ffmpegLGPLVerified = compliance.isClean
        #if os(macOS)
        self.diagnostics.engineName = "FramaMpvDynamic (MH_DYLIB LGPL) · Metal EDR"
        #elseif os(iOS)
        self.diagnostics.engineName = "FramaFFmpegDynamic (LGPL-2.1) · VideoToolbox EDR"
        let backend = FFmpegSampleBufferBackend(
            displayLayer: sampleBufferDisplayLayer,
            isHeadless: headless
        )
        self.iosFFmpegBackend = backend
        wireIOSFFmpegBackendCallbacks(backend)
        // Synchronize initial & hardware button volume with `AVAudioSession.outputVolume` WITHOUT calling
        // `setActive(true)` at cold start (so background Apple Music / Spotify is NEVER interrupted until a video actually plays `[C11-P1-01]`)!
        let audioSession = AVAudioSession.sharedInstance()
        self.volumePercent = max(0.0, min(100.0, Double(audioSession.outputVolume) * 100.0))
        self.avOutputVolumeObservation = audioSession.observe(\.outputVolume, options: [.new]) { [weak self] session, _ in
            let latestPct = max(0.0, min(100.0, Double(session.outputVolume) * 100.0))
            Task { @MainActor [weak self] in
                guard let self else { return }
                guard Date().timeIntervalSince(self.lastProgrammaticVolumeChangeAt) > 0.22 else { return }
                self.volumePercent = latestPct
            }
        }
        #else
        self.diagnostics.engineName = "AVFoundation Hardware · tvOS"
        #endif
    }

    deinit {
        _loopbackSubtitleSession?.invalidateAndCancel()
        sleepPreventer.releaseAssertion()
        for tempFile in stagedTempSubtitleFiles {
            try? FileManager.default.removeItem(at: tempFile)
        }
        #if os(macOS)
        if let obs = macPiPTimeObserver {
            pipCompanionPlayer.removeTimeObserver(obs)
            macPiPTimeObserver = nil
        }
        if let endObs = macPiPEndObserver {
            NotificationCenter.default.removeObserver(endObs)
            macPiPEndObserver = nil
        }
        macPiPTimeControlObservation?.invalidate()
        macPiPTimeControlObservation = nil
        let capturedHandle = mpvHandle
        let capturedWakeup = retainedWakeupPtr
        let retainedLayerAddr = UInt(bitPattern: Unmanaged.passRetained(renderMetalLayer).toOpaque())
        mpvHandle = nil
        retainedWakeupPtr = nil
        if let rawBox = capturedWakeup {
            let box = Unmanaged<WakeupBridgeBox>.fromOpaque(rawBox).takeUnretainedValue()
            box.cancelAndDetach()
        }
        if let handle = capturedHandle {
            mpv_set_wakeup_callback(handle, nil, nil)
            let rawHandle = UInt(bitPattern: handle)
            let rawWakeupAddr = capturedWakeup.map { UInt(bitPattern: $0) } ?? 0
            DispatchQueue.global(qos: .utility).async {
                if let ptr = OpaquePointer(bitPattern: rawHandle) {
                    mpv_terminate_destroy(ptr)
                }
                if rawWakeupAddr != 0, let wakeupPtr = UnsafeMutableRawPointer(bitPattern: rawWakeupAddr) {
                    Unmanaged<WakeupBridgeBox>.fromOpaque(wakeupPtr).release()
                }
                Self.adjustLiveHandleCount(-1)
                DispatchQueue.main.async {
                    if let layerPtr = UnsafeMutableRawPointer(bitPattern: retainedLayerAddr) {
                        Unmanaged<CAMetalLayer>.fromOpaque(layerPtr).release()
                    }
                }
            }
        } else {
            if let layerPtr = UnsafeMutableRawPointer(bitPattern: retainedLayerAddr) {
                Unmanaged<CAMetalLayer>.fromOpaque(layerPtr).release()
            }
            if let rawBox = capturedWakeup {
                Unmanaged<WakeupBridgeBox>.fromOpaque(rawBox).release()
            }
        }
        #elseif os(iOS)
        externalSubtitleLoadTask?.cancel()
        avOutputVolumeObservation?.invalidate()
        let capturedBackend = iosFFmpegBackend
        iosFFmpegBackend = nil
        capturedBackend?.cancelForDeinit()
        #else
        externalSubtitleLoadTask?.cancel()
        if let obs = avTimeObserver {
            pipCompanionPlayer.removeTimeObserver(obs)
            avTimeObserver = nil
        }
        if let endObs = avEndObserver {
            NotificationCenter.default.removeObserver(endObs)
        }
        if let failObs = avFailedObserver {
            NotificationCenter.default.removeObserver(failObs)
        }
        avStatusObservation?.invalidate()
        avTimeControlObservation?.invalidate()
        #endif
    }

    // MARK: - Surface & EDR Configuration

    public func configureMetalLayerColorspace(for mode: FramaToneMappingMode) {
        switch mode {
        case .edr, .bt2020:
            renderMetalLayer.wantsExtendedDynamicRangeContent = true
            renderMetalLayer.pixelFormat = .rgba16Float
            if let pq = CGColorSpace(name: CGColorSpace.itur_2100_PQ) {
                renderMetalLayer.colorspace = pq
            } else if let ext = CGColorSpace(name: CGColorSpace.extendedLinearSRGB) {
                renderMetalLayer.colorspace = ext
            }
        case .sdr:
            renderMetalLayer.wantsExtendedDynamicRangeContent = false
            renderMetalLayer.pixelFormat = .bgra8Unorm
            if let srgb = CGColorSpace(name: CGColorSpace.sRGB) {
                renderMetalLayer.colorspace = srgb
            }
        }
    }

    public func updateDisplayEDRHeadroom(_ headroom: Double) {
        let clamped = max(1.0, headroom)
        diagnostics.edrHeadroomRatio = clamped
        switch toneMappingMode {
        case .edr:
            diagnostics.estimatedPeakNits = clamped <= 1.05 ? 1000 : max(400, min(1600, Int((clamped * 200.0).rounded())))
        case .bt2020:
            diagnostics.estimatedPeakNits = 1000
        case .sdr:
            diagnostics.estimatedPeakNits = 203
        }
    }

    public func setControlsOverlayVisible(_ visible: Bool) {
        controlsOverlayVisible = visible
        #if os(macOS)
        if let handle = mpvHandle {
            applyMpvSubtitleMargins(on: handle)
        }
        #endif
    }

    /// Dynamically scales `libmpv`'s 720p-coordinate `sub-margin-y` to the active viewport height and
    /// SwiftUI clearance so real macOS windows (620pt / 900pt / 480x270) match snapshots pixel-for-pixel (`[R12-B-P1-03]`).
    public func updateSubtitleViewportMetrics(heightPt: Double, bottomClearancePt: Double) {
        let clampedH = max(204.0, heightPt)
        let clampedClearance = max(12.0, bottomClearancePt)
        guard abs(clampedH - lastSubtitleViewportHeightPt) >= 4.0
            || abs(clampedClearance - lastSubtitleBottomClearancePt) >= 4.0
        else { return }
        lastSubtitleViewportHeightPt = clampedH
        lastSubtitleBottomClearancePt = clampedClearance
        #if os(macOS)
        if let handle = mpvHandle {
            applyMpvSubtitleMargins(on: handle)
        }
        #endif
    }

    public func setInspectorDrawerInset(_ trailingPt: Double) {
        inspectorTrailingDrawerPt = max(0, trailingPt)
        #if os(macOS)
        if let handle = mpvHandle {
            applyMpvSubtitleMargins(on: handle)
        }
        #endif
    }

    /// Notifies the active video backend that its host surface frame/backing-scale changed
    /// (e.g. macOS fullscreen transition or window resize) with 32ms debounce so MoltenVK / mpv
    /// rebuilds its swapchain without blocking the main thread during live drag (`[C-P1-03, MAC-P2-01]`).
    public func notifySurfaceGeometryChanged(immediate: Bool = false) {
        #if os(macOS)
        guard !isHeadless, macPlaybackOwner == .mpv else { return }
        geometryRefreshTask?.cancel()
        let performRefresh: @MainActor () -> Void = { [weak self] in
            guard let self, let handle = self.mpvHandle, !self.isShuttingDown, self.macPlaybackOwner == .mpv else { return }
            self.applyAspectModeOptions(self.aspectMode, on: handle)
            // When paused, poke mpv video output gently so MoltenVK redraws the paused frame into the new swapchain
            if self.state == .paused {
                _ = mpv_set_property_string(handle, "video-sync", "audio")
            }
        }
        if immediate {
            performRefresh()
        } else {
            geometryRefreshTask = Task { @MainActor in
                try? await Task.sleep(nanoseconds: 32_000_000)
                guard !Task.isCancelled else { return }
                performRefresh()
            }
        }
        #endif
    }

    #if os(macOS)
    private func applyMpvSubtitleMargins(on handle: OpaquePointer) {
        let fallbackClearance: Double = controlsOverlayVisible ? 168.0 : 44.0
        let effectiveClearance = lastSubtitleViewportHeightPt >= 204.0 ? lastSubtitleBottomClearancePt : fallbackClearance
        // Convert logical SwiftUI points to libmpv's canonical 720p OSD coordinate space (`[R12-B-P1-03]`)!
        let scaledMarginY = Int((effectiveClearance * 720.0 / max(204.0, lastSubtitleViewportHeightPt)).rounded())
        let marginY = max(22, min(220, scaledMarginY))
        _ = mpv_set_property_string(handle, "sub-margin-y", "\(marginY)")
        // Keep a consistent horizontal safe margin (32px) instead of squeezing subtitles bilaterally (`[R11-B-P1-4]`).
        _ = mpv_set_property_string(handle, "sub-margin-x", "32")
    }
    #endif

    public func failWithMessage(_ message: String) {
        sleepPreventer.releaseAssertion()
        state = .failed(FramaRedactor.redactText(message))
    }

    // MARK: - Media Loading & Transport

    public func load(_ request: FramaMediaLoadRequest) throws {
        state = .loading
        currentTimeSec = request.startPositionSec
        bufferedTimeSec = request.startPositionSec
        durationSec = 0
        currentSubtitleText = ""
        currentSubtitleBitmap = nil
        audioTracks = []
        subtitleTracks = []
        chapters = []
        selectedAudioTrackID = nil
        selectedSubtitleTrackID = nil
        nextSyntheticSubtitleTrackID = 1000
        // Reset per-episode / per-movie subtitle & audio sync offsets and stale HDR diagnostics (`[A8-P1-04, C8-P2-08]`)
        subtitleDelaySec = 0.0
        audioDelayMs = 0
        diagnostics.videoCodec = ""
        diagnostics.audioCodec = ""
        diagnostics.pixelFormat = ""
        diagnostics.colorPrimaries = ""
        diagnostics.transferGamma = ""
        diagnostics.videoWidth = 0
        diagnostics.videoHeight = 0
        diagnostics.videoBitrateMbps = 0
        diagnostics.droppedFrames = 0
        localMountedSubtitles.removeAll()
        for tempFile in stagedTempSubtitleFiles {
            try? FileManager.default.removeItem(at: tempFile)
        }
        stagedTempSubtitleFiles.removeAll()
        externalCueTable.removeAll()
        toneMappingMode = request.toneMappingMode
        aspectMode = request.aspectMode
        subtitleScale = request.subtitleScale
        isAudioOnlyBackground = false
        activeMediaRequest = request
        macPlaybackOwner = .mpv
        pipHandoffGeneration &+= 1
        desiredPlayIntentDuringPiPHandoff = true
        latestDesiredSeekDuringPiPHandoff = nil
        macPiPMediaSelectionTask?.cancel()
        macPiPMediaSelectionTask = nil
        pendingRememberedSelection = nil
        syncHardwareVolumeFromSystemIfNeeded()
        configureMetalLayerColorspace(for: request.toneMappingMode)

        #if os(macOS)
        // Zero background dual-streaming! Never spin up a concurrent muted `AVPlayer` during normal playback.
        // Determine PiP compatibility from BOTH URL extension AND explicit `containerHint` (unlocking opaque loopback `/r/{token}` MP4/MOV/HLS)!
        teardownMacPiPObservers()
        pipCompanionPlayer.pause()
        pipCompanionPlayer.replaceCurrentItem(with: nil)
        let extLower = request.streamURL.pathExtension.lowercased()
        let pathLower = request.streamURL.path.lowercased()
        let hintLower = (request.containerHint ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .trimmingCharacters(in: CharacterSet(charactersIn: "."))
            .lowercased()
        let pipContainers: Set<String> = ["mp4", "m4v", "mov", "m3u8", "hls"]
        canEnterSystemPiPOnDemand = pipContainers.contains(extLower)
            || pipContainers.contains(hintLower)
            || hintLower.contains("mp4")
            || hintLower.contains("mov")
            || pathLower.hasSuffix(".m3u8")
        // Serialize behind any in-flight `pendingTeardownTask` so two `mpv_handle` instances NEVER share `wid` (`[C-P1-03, C-P2-6]`)!
        isShuttingDown = false
        deferredPauseIntentDuringTeardown = false
        deferredLocalSubtitlesAfterTeardown.removeAll()
        deferredLoadSequence &+= 1
        let loadSeq = deferredLoadSequence
        if let teardown = pendingTeardownTask {
            deferredLoadRequestAfterTeardown = (token: loadSeq, request: request)
            Task { @MainActor [weak self] in
                await teardown.value
                guard let self,
                      let pending = self.deferredLoadRequestAfterTeardown,
                      pending.token == loadSeq
                else { return }
                self.deferredLoadRequestAfterTeardown = nil
                do {
                    try self.loadViaMpvDynamic(pending.request)
                } catch {
                    self.failWithMessage(error.localizedDescription)
                }
            }
        } else {
            deferredLoadRequestAfterTeardown = nil
            try loadViaMpvDynamic(request)
        }
        #elseif os(iOS)
        // Native AVSampleBufferDisplayLayer supports system PiP across ALL containers including MKV / TS / MP4 / HLS!
        canEnterSystemPiPOnDemand = true
        loadViaIOSFFmpeg(request)
        #else
        canEnterSystemPiPOnDemand = true
        pipCompanionPlayer.volume = 1.0
        loadViaAVFoundation(request)
        #endif
    }

    public func setPendingRememberedTrackSelection(_ selection: RememberedTrackSelection?) {
        pendingRememberedSelection = selection
        applyPendingRememberedTrackSelectionIfReady()
    }

    private func applyPendingRememberedTrackSelectionIfReady() {
        guard let mem = pendingRememberedSelection else { return }
        var appliedAudio = !mem.hasAudioPreference
        var appliedSub = !mem.hasSubtitlePreference

        if mem.hasAudioPreference && !audioTracks.isEmpty {
            if mem.exactSourceMatch,
               let idx = mem.audioTrackIndex,
               let exact = audioTracks.first(where: { $0.mpvTrackID == Int(idx) })
            {
                selectAudioTrack(exact.mpvTrackID, userInitiated: false)
                appliedAudio = true
            } else if let lang = mem.audioLanguage, !lang.isEmpty,
                      let byLang = audioTracks.first(where: {
                          FramaLanguageMatcher.matches(trackLanguage: $0.language, trackTitle: $0.title, preferredCode: lang)
                      })
            {
                selectAudioTrack(byLang.mpvTrackID, userInitiated: false)
                appliedAudio = true
            } else if let label = mem.audioLabel?.lowercased(), !label.isEmpty,
                      let byLabel = audioTracks.first(where: { $0.title.lowercased() == label })
            {
                selectAudioTrack(byLabel.mpvTrackID, userInitiated: false)
                appliedAudio = true
            } else if let idx = mem.audioTrackIndex,
                      let exact = audioTracks.first(where: { $0.mpvTrackID == Int(idx) })
            {
                selectAudioTrack(exact.mpvTrackID, userInitiated: false)
                appliedAudio = true
            }
        }

        if mem.hasSubtitlePreference {
            if mem.subtitleOff {
                selectSubtitleTrack(0, userInitiated: false)
                appliedSub = true
            } else if !subtitleTracks.isEmpty {
                if mem.exactSourceMatch,
                   let idx = mem.subtitleTrackIndex,
                   let exact = subtitleTracks.first(where: { $0.mpvTrackID == Int(idx) })
                {
                    selectSubtitleTrack(exact.mpvTrackID, userInitiated: false)
                    appliedSub = true
                } else if let label = mem.subtitleLabel?.lowercased(), !label.isEmpty,
                          let byLabel = subtitleTracks.first(where: { $0.title.lowercased() == label })
                {
                    selectSubtitleTrack(byLabel.mpvTrackID, userInitiated: false)
                    appliedSub = true
                } else if let lang = mem.subtitleLanguage, !lang.isEmpty,
                          let byLang = subtitleTracks.first(where: {
                              FramaLanguageMatcher.matches(trackLanguage: $0.language, trackTitle: $0.title, preferredCode: lang)
                          })
                {
                    selectSubtitleTrack(byLang.mpvTrackID, userInitiated: false)
                    appliedSub = true
                } else if let idx = mem.subtitleTrackIndex,
                          let exact = subtitleTracks.first(where: { $0.mpvTrackID == Int(idx) })
                {
                    selectSubtitleTrack(exact.mpvTrackID, userInitiated: false)
                    appliedSub = true
                }
            }
        }

        if appliedAudio && appliedSub {
            pendingRememberedSelection = nil
        }
    }

    /// On-demand macOS PiP handoff with strict single-engine ownership (`MacPlaybackOwner`):
    /// pauses `mpv` and hands audio+video exclusively to `AVPlayer` while PiP is active,
    /// atomically rolling back to `mpv` if preparation fails, and returning ownership when PiP closes.
    public func beginOnDemandPiPHandoffIfNeeded() async -> Bool {
        #if os(macOS)
        guard canEnterSystemPiPOnDemand, let req = activeMediaRequest else { return false }
        if macPlaybackOwner == .avPictureInPicture, pipCompanionPlayer.currentItem?.status == .readyToPlay {
            return true
        }
        pipHandoffGeneration &+= 1
        let expectedGen = pipHandoffGeneration
        let handoffSec = currentTimeSec
        latestDesiredSeekDuringPiPHandoff = handoffSec
        desiredPlayIntentDuringPiPHandoff = state.isActivePlaying
        macPlaybackOwner = .handingOff

        if pendingTeardownTask != nil || deferredLoadRequestAfterTeardown != nil {
            deferredPauseIntentDuringTeardown = true
        }
        if let handle = mpvHandle {
            var pauseFlag: Int32 = 1
            _ = mpv_set_property(handle, "pause", MPV_FORMAT_FLAG, &pauseFlag)
        }
        let asset: AVURLAsset
        if !req.httpHeaders.isEmpty && !req.streamURL.isFileURL {
            asset = AVURLAsset(url: req.streamURL, options: ["AVURLAssetHTTPHeaderFieldsKey": req.httpHeaders])
        } else {
            asset = AVURLAsset(url: req.streamURL)
        }
        let item = AVPlayerItem(asset: asset)
        item.audioTimePitchAlgorithm = .timeDomain
        pipCompanionPlayer.isMuted = isMuted
        pipCompanionPlayer.volume = Float(volumePercent / 100.0)
        pipCompanionPlayer.replaceCurrentItem(with: item)

        let rollbackFailedHandoff: () -> Bool = { [weak self] in
            guard let self, self.pipHandoffGeneration == expectedGen else { return false }
            let latestShouldPlay = self.desiredPlayIntentDuringPiPHandoff
            let targetSec = self.latestDesiredSeekDuringPiPHandoff ?? handoffSec
            self.latestDesiredSeekDuringPiPHandoff = nil
            self.macPlaybackOwner = .mpv
            self.pipCompanionPlayer.pause()
            self.pipCompanionPlayer.replaceCurrentItem(with: nil)
            if targetSec > 0.25 {
                self.seek(to: targetSec, userInitiated: false)
            }
            if latestShouldPlay {
                self.play()
            } else {
                self.pause()
            }
            return false
        }

        for _ in 0..<25 {
            guard pipHandoffGeneration == expectedGen, !isShuttingDown else { return false }
            if item.status == .readyToPlay { break }
            if item.status == .failed {
                return rollbackFailedHandoff()
            }
            try? await Task.sleep(nanoseconds: 80_000_000)
        }
        guard pipHandoffGeneration == expectedGen, !isShuttingDown, item.status == .readyToPlay else {
            return rollbackFailedHandoff()
        }
        let targetHandoffSec = latestDesiredSeekDuringPiPHandoff ?? handoffSec
        if targetHandoffSec > 0.25 {
            let cm = CMTime(seconds: targetHandoffSec, preferredTimescale: 600)
            await pipCompanionPlayer.seek(to: cm, toleranceBefore: .zero, toleranceAfter: .zero)
        }
        guard pipHandoffGeneration == expectedGen, !isShuttingDown else { return false }
        latestDesiredSeekDuringPiPHandoff = nil
        macPlaybackOwner = .avPictureInPicture
        syncMacPiPMediaSelectionToCurrentTracks(on: item)
        installMacPiPObservers(for: item)
        if desiredPlayIntentDuringPiPHandoff {
            pipCompanionPlayer.playImmediately(atRate: Float(playbackSpeed))
            state = .playing
            sleepPreventer.update(for: .playing)
        } else {
            pipCompanionPlayer.pause()
            state = .paused
            sleepPreventer.update(for: .paused)
        }
        return true
        #else
        return true
        #endif
    }

    public func endOnDemandPiPHandoffIfNeeded() {
        #if os(macOS)
        guard macPlaybackOwner != .mpv else { return }
        let wasHandingOff = (macPlaybackOwner == .handingOff)
        pipHandoffGeneration &+= 1
        let resumedSec = pipCompanionPlayer.currentTime().seconds
        // Preserve original play intent if PiP handoff is cancelled while AVPlayerItem is still loading (`[R12-CD-P2-03]`)!
        let wasPlaying = wasHandingOff ? desiredPlayIntentDuringPiPHandoff : (pipCompanionPlayer.rate > 0)
        teardownMacPiPObservers()
        macPlaybackOwner = .mpv
        pipCompanionPlayer.pause()
        pipCompanionPlayer.replaceCurrentItem(with: nil)
        if resumedSec.isFinite && resumedSec > 0.25 {
            seek(to: resumedSec, userInitiated: false)
        }
        if wasPlaying {
            play()
        } else {
            pause()
        }
        #endif
    }

    #if os(macOS)
    private func syncMacPiPMediaSelectionToCurrentTracks(on item: AVPlayerItem) {
        macPiPMediaSelectionTask?.cancel()
        macPiPMediaSelectionGeneration &+= 1
        let expectedSelGen = macPiPMediaSelectionGeneration
        let currentAid = selectedAudioTrackID
        let currentSid = selectedSubtitleTrackID
        let snapshotAudioTracks = audioTracks
        let snapshotSubtitleTracks = subtitleTracks
        macPiPMediaSelectionTask = Task { @MainActor [weak self, weak item] in
            guard let self, let item,
                  self.macPiPMediaSelectionGeneration == expectedSelGen,
                  self.pipCompanionPlayer.currentItem === item
            else { return }
            if let aid = currentAid,
               let selectedTrack = snapshotAudioTracks.first(where: { $0.mpvTrackID == aid }),
               let audibleGroup = try? await item.asset.loadMediaSelectionGroup(for: .audible)
            {
                guard !Task.isCancelled, self.macPiPMediaSelectionGeneration == expectedSelGen else { return }
                let idx = snapshotAudioTracks.firstIndex(where: { $0.mpvTrackID == aid })
                let titleLower = selectedTrack.title.lowercased()
                if let exactTitleAndLang = audibleGroup.options.first(where: {
                    !titleLower.isEmpty && $0.displayName.lowercased() == titleLower
                }) {
                    item.select(exactTitleAndLang, in: audibleGroup)
                } else if let idx, idx < audibleGroup.options.count {
                    item.select(audibleGroup.options[idx], in: audibleGroup)
                } else if let lang = selectedTrack.language,
                          let byLang = audibleGroup.options.first(where: {
                              FramaLanguageMatcher.matches(
                                  trackLanguage: $0.extendedLanguageTag ?? $0.locale?.identifier,
                                  trackTitle: $0.displayName,
                                  preferredCode: lang
                              )
                          })
                {
                    item.select(byLang, in: audibleGroup)
                }
            }
            if let legibleGroup = try? await item.asset.loadMediaSelectionGroup(for: .legible) {
                guard !Task.isCancelled, self.macPiPMediaSelectionGeneration == expectedSelGen else { return }
                if let sid = currentSid, sid > 0,
                   let selectedSub = snapshotSubtitleTracks.first(where: { $0.mpvTrackID == sid })
                {
                    if let subLang = selectedSub.language,
                       let byLang = legibleGroup.options.first(where: {
                           FramaLanguageMatcher.matches(
                               trackLanguage: $0.extendedLanguageTag ?? $0.locale?.identifier,
                               trackTitle: $0.displayName,
                               preferredCode: subLang
                           )
                       })
                    {
                        item.select(byLang, in: legibleGroup)
                    }
                } else {
                    item.select(nil, in: legibleGroup)
                }
            }
        }
    }

    private func teardownMacPiPObservers() {
        if let obs = macPiPTimeObserver {
            pipCompanionPlayer.removeTimeObserver(obs)
            macPiPTimeObserver = nil
        }
        if let endObs = macPiPEndObserver {
            NotificationCenter.default.removeObserver(endObs)
            macPiPEndObserver = nil
        }
        macPiPTimeControlObservation?.invalidate()
        macPiPTimeControlObservation = nil
    }

    private func installMacPiPObservers(for item: AVPlayerItem) {
        teardownMacPiPObservers()
        let interval = CMTime(seconds: 0.2, preferredTimescale: 600)
        macPiPTimeObserver = pipCompanionPlayer.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            MainActor.assumeIsolated {
                guard let self, !self.isShuttingDown, self.macPlaybackOwner == .avPictureInPicture else { return }
                let sec = max(0, time.seconds.isFinite ? time.seconds : 0)
                if abs(sec - self.currentTimeSec) >= 0.08 {
                    self.currentTimeSec = sec
                }
                if let dur = self.pipCompanionPlayer.currentItem?.duration.seconds, dur.isFinite, dur > 0 {
                    self.durationSec = dur
                }
                if let range = self.pipCompanionPlayer.currentItem?.loadedTimeRanges.first?.timeRangeValue {
                    let end = CMTimeGetSeconds(range.start) + CMTimeGetSeconds(range.duration)
                    if end.isFinite {
                        self.bufferedTimeSec = max(sec, end)
                    }
                }
                if let subID = self.selectedSubtitleTrackID, subID > 0, self.externalCueTable[subID] != nil {
                    self.updateActiveExternalSubtitleCue(at: sec, forTrackID: subID)
                }
                let now = Date()
                if now.timeIntervalSince(self.lastFrequentUpdateAt) >= 0.4 {
                    self.lastFrequentUpdateAt = now
                    self.onFrequentTimeUpdate?(sec)
                }
                if now.timeIntervalSince(self.lastMilestoneReportAt) >= 12.0 {
                    self.lastMilestoneReportAt = now
                    self.onPositionMilestone?(sec, !self.state.isActivePlaying)
                }
            }
        }
        macPiPEndObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self, !self.isShuttingDown, self.macPlaybackOwner == .avPictureInPicture else { return }
                self.state = .ended
                self.sleepPreventer.releaseAssertion()
                self.onPlaybackEnded?()
            }
        }
        macPiPTimeControlObservation = pipCompanionPlayer.observe(\.timeControlStatus, options: [.new]) { [weak self] player, _ in
            Task { @MainActor [weak self] in
                guard let self, !self.isShuttingDown, self.macPlaybackOwner == .avPictureInPicture else { return }
                switch player.timeControlStatus {
                case .waitingToPlayAtSpecifiedRate:
                    if player.currentItem?.status == .readyToPlay {
                        self.state = .buffering
                    }
                case .playing:
                    if self.state != .playing {
                        self.state = .playing
                        self.sleepPreventer.update(for: .playing)
                    }
                case .paused:
                    if player.currentItem?.status == .readyToPlay && self.state != .ended && self.state != .paused {
                        self.state = .paused
                        self.sleepPreventer.update(for: .paused)
                        self.onPositionMilestone?(self.currentTimeSec, true)
                    }
                @unknown default:
                    break
                }
            }
        }
    }
    #endif

    public func play() {
        // Never blindly promote `.idle` or `.failed` into `.playing` (and hold DisplaySleepPreventer)
        // when Lock Screen / AirPods media keys fire after a stream error or before load (`[C8-P2-3]`)!
        switch state {
        case .idle, .failed:
            return
        default:
            break
        }
        // Rewind to 0s when play() is invoked from `.ended` (e.g. iOS PiP, Lock Screen, Control Center,
        // or AirPods media key) so playback restarts cleanly instead of re-firing EOF (`[C7-P1-02]`)!
        if state == .ended {
            seek(to: 0, userInitiated: true)
        }
        #if os(macOS)
        if macPlaybackOwner == .handingOff {
            desiredPlayIntentDuringPiPHandoff = true
            if let handle = mpvHandle {
                var forcePause: Int32 = 1
                _ = mpv_set_property(handle, "pause", MPV_FORMAT_FLAG, &forcePause)
            }
        } else if macPlaybackOwner == .avPictureInPicture {
            if let handle = mpvHandle {
                var forcePause: Int32 = 1
                _ = mpv_set_property(handle, "pause", MPV_FORMAT_FLAG, &forcePause)
            }
            pipCompanionPlayer.playImmediately(atRate: Float(playbackSpeed))
        } else {
            deferredPauseIntentDuringTeardown = false
            guard let handle = mpvHandle else {
                if deferredLoadRequestAfterTeardown != nil || pendingTeardownTask != nil {
                    state = .playing
                    sleepPreventer.update(for: .playing)
                }
                return
            }
            var pauseFlag: Int32 = 0
            _ = mpv_set_property(handle, "pause", MPV_FORMAT_FLAG, &pauseFlag)
        }
        state = .playing
        sleepPreventer.update(for: .playing)
        #elseif os(iOS)
        iosFFmpegBackend?.play()
        // While iOS worker is actively loading or rebuffering, let the worker's own ready callback promote `.playing`
        // so we never mask buffering spinners or lock display sleep prematurely (`[C8-P2-3]`).
        if state != .loading && state != .buffering {
            state = .playing
            sleepPreventer.update(for: .playing)
        }
        #else
        pipCompanionPlayer.playImmediately(atRate: Float(playbackSpeed))
        state = .playing
        sleepPreventer.update(for: .playing)
        #endif
    }

    public func pause() {
        if isTemporaryHold2x {
            endTemporarySpeedHold()
        }
        #if os(macOS)
        if macPlaybackOwner == .handingOff {
            desiredPlayIntentDuringPiPHandoff = false
            pipCompanionPlayer.pause()
        } else if macPlaybackOwner == .avPictureInPicture {
            pipCompanionPlayer.pause()
        }
        if pendingTeardownTask != nil || deferredLoadRequestAfterTeardown != nil {
            deferredPauseIntentDuringTeardown = true
        }
        if let handle = mpvHandle {
            var pauseFlag: Int32 = 1
            _ = mpv_set_property(handle, "pause", MPV_FORMAT_FLAG, &pauseFlag)
        }
        #elseif os(iOS)
        iosFFmpegBackend?.pause()
        #else
        pipCompanionPlayer.pause()
        #endif
        if state != .idle && state != .ended && !state.isFailed {
            state = .paused
        }
        sleepPreventer.update(for: .paused)
        if state != .idle && !state.isFailed {
            onPositionMilestone?(currentTimeSec, true)
        }
    }

    internal func _setEndedStateForTesting(durationSec: Double) {
        self.durationSec = durationSec
        self.currentTimeSec = durationSec
        self.state = .ended
    }

    internal func _setFailedStateForTesting(_ message: String = "Test stream failure") {
        self.state = .failed(message)
        sleepPreventer.update(for: self.state)
    }

    #if os(iOS)
    internal func _simulateIOSRebufferingLockForTesting() {
        iosFFmpegBackend?._simulateRebufferingLockForTesting()
    }

    internal var _isIOSRebufferingLockedForTesting: Bool {
        iosFFmpegBackend?._isRebufferingLockedForTesting ?? false
    }
    #endif

    public func togglePlayPause() {
        if state == .ended {
            seek(to: 0, userInitiated: true)
            play()
            return
        }
        if state.isActivePlaying {
            pause()
        } else {
            play()
        }
    }

    public func seek(to positionSec: Double, userInitiated: Bool = false) {
        guard !state.isFailed, state != .idle else { return }
        let upper = durationSec > 0 ? durationSec : max(positionSec, 0)
        let clamped = max(0, min(upper, positionSec))
        #if os(macOS)
        if macPlaybackOwner == .handingOff {
            latestDesiredSeekDuringPiPHandoff = clamped
            currentTimeSec = clamped
        } else if macPlaybackOwner == .avPictureInPicture, pipCompanionPlayer.currentItem != nil {
            currentTimeSec = clamped
            let cm = CMTime(seconds: clamped, preferredTimescale: 600)
            pipCompanionPlayer.seek(to: cm, toleranceBefore: .zero, toleranceAfter: .zero)
        } else if let handle = mpvHandle {
            if (try? command(["seek", String(format: "%.3f", clamped), "absolute+exact"], on: handle)) != nil {
                currentTimeSec = clamped
            }
        }
        #elseif os(iOS)
        currentTimeSec = clamped
        iosFFmpegBackend?.seek(to: clamped)
        if let subID = selectedSubtitleTrackID, subID > 0, externalCueTable[subID] != nil {
            updateActiveExternalSubtitleCue(at: clamped, forTrackID: subID)
        }
        #else
        currentTimeSec = clamped
        let cm = CMTime(seconds: clamped, preferredTimescale: 600)
        pipCompanionPlayer.seek(to: cm, toleranceBefore: .zero, toleranceAfter: .zero)
        #endif
        // Exit `.ended` immediately when seeking back before EOF so subsequent `togglePlayPause()` resumes from the sought position instead of resetting to 00:00 (`[CD-P1-02]`)!
        if state == .ended && (durationSec <= 0 || clamped < max(0, durationSec - 0.25)) {
            #if os(macOS)
            let isPaused = mpvHandle.flatMap { getBoolProperty("pause", on: $0) } ?? true
            state = isPaused ? .paused : .playing
            #else
            state = .paused
            #endif
            sleepPreventer.update(for: state)
        }
        if userInitiated {
            onUserSeeked?(clamped)
        }
        onPositionMilestone?(clamped, !state.isActivePlaying)
    }

    public func stepFrame(forward: Bool) {
        // Protect terminal `.failed` recovery UI and `.idle` state from `,`/`.` frame-step shortcuts (`[R12-CD-P2-01]`)!
        guard !state.isFailed, state != .idle else { return }
        #if os(macOS)
        if macPlaybackOwner == .avPictureInPicture, let item = pipCompanionPlayer.currentItem {
            pipCompanionPlayer.pause()
            item.step(byCount: forward ? 1 : -1)
            state = .paused
            sleepPreventer.update(for: .paused)
        } else if let handle = mpvHandle {
            try? command([forward ? "frame-step" : "frame-back-step"], on: handle)
            state = .paused
            sleepPreventer.update(for: .paused)
        }
        #elseif os(iOS)
        iosFFmpegBackend?.stepFrame(forward: forward)
        state = .paused
        sleepPreventer.update(for: .paused)
        #else
        if let item = pipCompanionPlayer.currentItem {
            pipCompanionPlayer.pause()
            item.step(byCount: forward ? 1 : -1)
            state = .paused
            sleepPreventer.update(for: .paused)
        }
        #endif
    }

    public func seekRelative(by deltaSec: Double) {
        seek(to: currentTimeSec + deltaSec, userInitiated: true)
    }

    public func setSpeed(_ speed: Double) {
        let clamped = max(0.5, min(3.0, speed))
        playbackSpeed = clamped
        if !isTemporaryHold2x {
            speedBeforeTemporaryHold = clamped
        }
        #if os(macOS)
        if let handle = mpvHandle {
            var val = clamped
            _ = mpv_set_property(handle, "speed", MPV_FORMAT_DOUBLE, &val)
        }
        if state.isActivePlaying, pipCompanionPlayer.currentItem != nil {
            pipCompanionPlayer.rate = Float(clamped)
        }
        #elseif os(iOS)
        iosFFmpegBackend?.setSpeed(clamped)
        #else
        if state.isActivePlaying {
            pipCompanionPlayer.rate = Float(clamped)
        }
        #endif
    }

    public func beginTemporarySpeedHold(_ holdSpeed: Double = 2.0) {
        guard !isTemporaryHold2x else { return }
        speedBeforeTemporaryHold = playbackSpeed
        isTemporaryHold2x = true
        let clamped = max(0.5, min(3.0, holdSpeed))
        playbackSpeed = clamped
        #if os(macOS)
        if let handle = mpvHandle {
            var val = clamped
            _ = mpv_set_property(handle, "speed", MPV_FORMAT_DOUBLE, &val)
        }
        if state.isActivePlaying, pipCompanionPlayer.currentItem != nil {
            pipCompanionPlayer.rate = Float(clamped)
        }
        #elseif os(iOS)
        iosFFmpegBackend?.setSpeed(clamped)
        #else
        if state.isActivePlaying {
            pipCompanionPlayer.rate = Float(clamped)
        }
        #endif
    }

    public func endTemporarySpeedHold() {
        guard isTemporaryHold2x else { return }
        isTemporaryHold2x = false
        setSpeed(speedBeforeTemporaryHold)
    }

    public func syncHardwareVolumeFromSystemIfNeeded() {
        #if os(iOS)
        guard Date().timeIntervalSince(lastProgrammaticVolumeChangeAt) > 0.22 else { return }
        volumePercent = max(0.0, min(100.0, SystemVolumeBridge.shared.currentPercent))
        #endif
    }

    public func setVolume(_ percent: Double) {
        let clamped = max(0, min(100, percent))
        volumePercent = clamped
        lastProgrammaticVolumeChangeAt = Date()
        if clamped > 0 && isMuted {
            setMuted(false)
        }
        #if os(macOS)
        if let handle = mpvHandle {
            var val = clamped
            _ = mpv_set_property(handle, "volume", MPV_FORMAT_DOUBLE, &val)
        }
        if macPlaybackOwner == .avPictureInPicture {
            pipCompanionPlayer.volume = Float(clamped / 100.0)
        }
        #elseif os(iOS)
        // Drive hardware system volume via MPVolumeView while keeping AVSampleBufferAudioRenderer at 100% unity gain (`A-P1-13`)!
        if !SystemVolumeBridge.shared.setSystemVolume(percent: clamped) {
            iosFFmpegBackend?.audioRenderer.volume = Float(clamped / 100.0)
        } else {
            iosFFmpegBackend?.audioRenderer.volume = 1.0
        }
        #else
        pipCompanionPlayer.volume = Float(clamped / 100.0)
        #endif
    }

    public func setMuted(_ muted: Bool) {
        isMuted = muted
        #if os(macOS)
        if let handle = mpvHandle {
            var flag: Int32 = muted ? 1 : 0
            _ = mpv_set_property(handle, "mute", MPV_FORMAT_FLAG, &flag)
        }
        pipCompanionPlayer.isMuted = muted
        #elseif os(iOS)
        iosFFmpegBackend?.setMuted(muted)
        #else
        pipCompanionPlayer.isMuted = muted
        #endif
    }

    public func selectAudioTrack(_ mpvTrackID: Int, userInitiated: Bool = true) {
        #if os(macOS)
        if let handle = mpvHandle {
            guard mpv_set_property_string(handle, "aid", String(mpvTrackID)) >= 0 else { return }
        }
        selectedAudioTrackID = mpvTrackID
        if macPlaybackOwner == .avPictureInPicture, let item = pipCompanionPlayer.currentItem {
            syncMacPiPMediaSelectionToCurrentTracks(on: item)
        }
        #elseif os(iOS)
        iosFFmpegBackend?.selectAudioTrack(mpvTrackID)
        selectedAudioTrackID = mpvTrackID
        #else
        if let currentItem = pipCompanionPlayer.currentItem,
           let (group, option) = avAudibleOptionsByID[mpvTrackID]
        {
            currentItem.select(option, in: group)
        }
        selectedAudioTrackID = mpvTrackID
        #endif
        if userInitiated {
            onTrackSelectionChanged?(selectedAudioTrackID, selectedSubtitleTrackID)
        }
    }

    public func selectSubtitleTrack(_ mpvTrackID: Int?, userInitiated: Bool = true) {
        #if os(macOS)
        if let handle = mpvHandle {
            if let id = mpvTrackID, id > 0 {
                if externalCueTable[id] != nil {
                    _ = mpv_set_property_string(handle, "sid", String(id))
                    updateActiveExternalSubtitleCue(at: currentTimeSec, forTrackID: id)
                } else {
                    guard mpv_set_property_string(handle, "sid", String(id)) >= 0 else { return }
                }
            } else {
                _ = mpv_set_property_string(handle, "sid", "no")
                currentSubtitleText = ""
            }
        } else if let id = mpvTrackID, id > 0, externalCueTable[id] != nil {
            updateActiveExternalSubtitleCue(at: currentTimeSec, forTrackID: id)
        }
        selectedSubtitleTrackID = mpvTrackID ?? 0
        if macPlaybackOwner == .avPictureInPicture, let item = pipCompanionPlayer.currentItem {
            syncMacPiPMediaSelectionToCurrentTracks(on: item)
        }
        #elseif os(iOS)
        let targetID = mpvTrackID ?? 0
        if targetID <= 0 {
            iosFFmpegBackend?.selectEmbeddedSubtitleTrack(nil)
            currentSubtitleText = ""
            currentSubtitleBitmap = nil
        } else if externalCueTable[targetID] != nil {
            // External sidecar SRT/ASS takes over; disable embedded subtitle decoding so there is zero overlap
            iosFFmpegBackend?.selectEmbeddedSubtitleTrack(nil)
            currentSubtitleBitmap = nil
            updateActiveExternalSubtitleCue(at: currentTimeSec, forTrackID: targetID)
        } else {
            currentSubtitleText = ""
            currentSubtitleBitmap = nil
            iosFFmpegBackend?.selectEmbeddedSubtitleTrack(targetID)
        }
        #else
        let targetID = mpvTrackID ?? 0
        if let currentItem = pipCompanionPlayer.currentItem {
            if targetID <= 0 {
                if let group = avLegibleOptionsByID.values.first?.0 {
                    currentItem.select(nil, in: group)
                }
                currentSubtitleText = ""
            } else if let (group, option) = avLegibleOptionsByID[targetID] {
                currentItem.select(option, in: group)
                currentSubtitleText = ""
            } else if externalCueTable[targetID] != nil {
                // Disable embedded legible track so AVPlayerLayer never double-renders over external SRT/ASS cues
                if let group = avLegibleOptionsByID.values.first?.0 {
                    currentItem.select(nil, in: group)
                }
                updateActiveExternalSubtitleCue(at: currentTimeSec, forTrackID: targetID)
            }
        }
        #endif
        selectedSubtitleTrackID = mpvTrackID ?? 0
        if (mpvTrackID ?? 0) <= 0 {
            currentSubtitleText = ""
            currentSubtitleBitmap = nil
        }
        if userInitiated {
            onTrackSelectionChanged?(selectedAudioTrackID, selectedSubtitleTrackID)
        }
    }

    @discardableResult
    public func mountLocalSubtitle(fileURL: URL) throws -> FramaPlayerTrack {
        let allowedExts: Set<String> = ["ass", "ssa", "srt", "vtt", "sub"]
        let ext = fileURL.pathExtension.lowercased()
        guard allowedExts.contains(ext) else {
            throw NSError(domain: "FramaPlayerKit", code: -2, userInfo: [
                NSLocalizedDescriptionKey: "仅支持挂载 .ass / .ssa / .srt / .vtt 字幕文件",
            ])
        }
        let scoped = fileURL.startAccessingSecurityScopedResource()
        defer {
            if scoped { fileURL.stopAccessingSecurityScopedResource() }
        }
        guard FileManager.default.fileExists(atPath: fileURL.path) else {
            throw NSError(domain: "FramaPlayerKit", code: -3, userInfo: [
                NSLocalizedDescriptionKey: "字幕文件不存在或无读取权限",
            ])
        }
        // Enforce subtitle file size ceiling BEFORE staging copy to prevent temp-dir disk bloat (`[C8-P2-6]`)
        let maxSubtitleBytes = (ext == "sub") ? (64 * 1024 * 1024) : (12 * 1024 * 1024)
        if let sizeVal = try? fileURL.resourceValues(forKeys: [.fileSizeKey]).fileSize,
           sizeVal > maxSubtitleBytes
        {
            let limitMB = maxSubtitleBytes / (1024 * 1024)
            throw NSError(domain: "FramaPlayerKit", code: -4, userInfo: [
                NSLocalizedDescriptionKey: "字幕文件体积超出 \(limitMB) MB 上限，已拒绝导入",
            ])
        }

        // Copy security-scoped external subtitle into app temp cache so libmpv/AVFoundation can read freely
        let stagedDir = FileManager.default.temporaryDirectory.appendingPathComponent("FramaStagedSubs", isDirectory: true)
        try FileManager.default.createDirectory(at: stagedDir, withIntermediateDirectories: true)
        let stagedURL = stagedDir.appendingPathComponent("\(UUID().uuidString.prefix(8))_\(fileURL.lastPathComponent)")
        try? FileManager.default.removeItem(at: stagedURL)
        try FileManager.default.copyItem(at: fileURL, to: stagedURL)

        if !localMountedSubtitles.contains(stagedURL) {
            localMountedSubtitles.append(stagedURL)
        }
        stagedTempSubtitleFiles.append(stagedURL)
        let parsedCues = Self.parseSubtitleCues(fromFile: stagedURL)

        let label = fileURL.lastPathComponent
        #if os(macOS)
        if !isHeadless {
            if pendingTeardownTask != nil || deferredLoadRequestAfterTeardown != nil {
                // Respect the teardown serialization gate so a second `mpv_handle` NEVER shares `wid`;
                // return a deferred descriptor without falling through into iOS synthetic track creation (`[CD-P2-03]`)!
                deferredLocalSubtitlesAfterTeardown.append((label: label, url: stagedURL))
                return FramaPlayerTrack(
                    id: "pending-local-\(stagedURL.lastPathComponent)",
                    kind: .subtitle,
                    mpvTrackID: 0,
                    title: label,
                    language: "本地",
                    codec: ext.uppercased(),
                    isExternal: true,
                    isLocalFile: true,
                    externalURL: stagedURL
                )
            } else {
                let handle = try ensureInitialized()
                if (try? command(["sub-add", stagedURL.path, "select", label], on: handle)) != nil {
                    refreshTrackLists()
                    if let mounted = subtitleTracks.last {
                        if !parsedCues.isEmpty {
                            externalCueTable[mounted.mpvTrackID] = parsedCues
                        }
                        selectedSubtitleTrackID = mounted.mpvTrackID
                        updateActiveExternalSubtitleCue(at: currentTimeSec, forTrackID: mounted.mpvTrackID)
                        return mounted
                    }
                } else {
                    // File load is still in flight before `MPV_EVENT_FILE_LOADED`: queue with `shouldSelect: true`
                    // and return without creating an orphan `local-1000` synthetic track (`[CD-P2-03]`)!
                    pendingExternalSubtitles.append((generation: mpvLoadGeneration, label: label, language: "本地", url: stagedURL, shouldSelect: true))
                    if let immediateCue = parsedCues.first(where: { currentTimeSec >= $0.start && currentTimeSec <= $0.end }) {
                        currentSubtitleText = immediateCue.text
                    }
                    return FramaPlayerTrack(
                        id: "pending-local-\(stagedURL.lastPathComponent)",
                        kind: .subtitle,
                        mpvTrackID: 0,
                        title: label,
                        language: "本地",
                        codec: ext.uppercased(),
                        isExternal: true,
                        isLocalFile: true,
                        externalURL: stagedURL
                    )
                }
            }
        }
        #endif

        let syntheticID = allocateSyntheticSubtitleTrackID()
        if !parsedCues.isEmpty {
            externalCueTable[syntheticID] = parsedCues
        }
        let fallbackTrack = FramaPlayerTrack(
            id: "local-\(syntheticID)",
            kind: .subtitle,
            mpvTrackID: syntheticID,
            title: label,
            language: "本地",
            codec: ext.uppercased(),
            isExternal: true,
            isLocalFile: true,
            externalURL: stagedURL
        )
        #if !os(macOS)
        avExternalTracks.append(fallbackTrack)
        #endif
        subtitleTracks.append(fallbackTrack)
        selectSubtitleTrack(syntheticID)
        updateActiveExternalSubtitleCue(at: currentTimeSec, forTrackID: syntheticID)
        return fallbackTrack
    }

    public func setAudioDelay(milliseconds: Int) {
        let clamped = max(-2000, min(2000, milliseconds))
        audioDelayMs = clamped
        #if os(macOS)
        guard let handle = mpvHandle else { return }
        var sec = Double(clamped) / 1000.0
        _ = mpv_set_property(handle, "audio-delay", MPV_FORMAT_DOUBLE, &sec)
        #elseif os(iOS)
        iosFFmpegBackend?.setAudioDelay(milliseconds: clamped)
        #endif
    }

    public func setSubtitleDelay(seconds: Double) {
        let clamped = max(-30.0, min(30.0, (seconds * 10.0).rounded() / 10.0))
        subtitleDelaySec = clamped
        if let subID = selectedSubtitleTrackID, subID > 0, externalCueTable[subID] != nil {
            updateActiveExternalSubtitleCue(at: currentTimeSec, forTrackID: subID)
        }
        #if os(macOS)
        guard let handle = mpvHandle else { return }
        var val = clamped
        _ = mpv_set_property(handle, "sub-delay", MPV_FORMAT_DOUBLE, &val)
        #elseif os(iOS)
        iosFFmpegBackend?.setSubtitleDelay(seconds: clamped)
        #endif
    }

    public func setSubtitleScale(_ scale: Double) {
        let clamped = max(0.6, min(2.0, scale))
        subtitleScale = clamped
        #if os(macOS)
        guard let handle = mpvHandle else { return }
        var val = clamped
        _ = mpv_set_property(handle, "sub-scale", MPV_FORMAT_DOUBLE, &val)
        #elseif os(tvOS)
        applyAVFoundationEmbeddedLegibleStyle()
        #endif
    }

    private var suppressNativeTextSubtitles: Bool = false

    public func setSubtitleBackdropBoxEnabled(_ enabled: Bool) {
        subtitleBackdropBoxEnabled = enabled
        #if os(macOS)
        if let handle = mpvHandle {
            applyMpvSubtitleBackdropStyle(enabled, on: handle)
        }
        #elseif os(tvOS)
        applyAVFoundationEmbeddedLegibleStyle()
        #endif
    }

    /// Toggles `libmpv` native on-video subtitle drawing (`sub-visibility`) while preserving live `sub-text`
    /// property observations so compact macOS mini windows (`360×204` / `480×270`) can render single-line primary
    /// cues cleanly in SwiftUI without duplicate text (`[B9-P1-01]`)!
    public func setSuppressNativeTextSubtitles(_ suppress: Bool) {
        guard suppressNativeTextSubtitles != suppress else { return }
        suppressNativeTextSubtitles = suppress
        #if os(macOS)
        if let handle = mpvHandle {
            _ = mpv_set_property_string(handle, "sub-visibility", suppress ? "no" : "yes")
        }
        #endif
    }

    public var isSelectedSubtitleExternalOrOverlay: Bool {
        #if os(macOS) || os(iOS)
        return true
        #else
        guard let subID = selectedSubtitleTrackID, subID > 0 else { return true }
        return externalCueTable[subID] != nil
        #endif
    }

    #if os(tvOS)
    private func applyAVFoundationEmbeddedLegibleStyle() {
        guard let item = pipCompanionPlayer.currentItem else { return }
        let pct = Int((subtitleScale * 100.0).rounded())
        let bgAlpha: CGFloat = subtitleBackdropBoxEnabled ? 0.50 : 0.0
        let attrs: [String: Any] = [
            kCMTextMarkupAttribute_RelativeFontSize as String: pct,
            kCMTextMarkupAttribute_BackgroundColorARGB as String: [bgAlpha, 0.03, 0.03, 0.05],
        ]
        if let rule = AVTextStyleRule(textMarkupAttributes: attrs) {
            item.textStyleRules = [rule]
        }
    }
    #endif

    public func setToneMappingMode(_ mode: FramaToneMappingMode) {
        toneMappingMode = mode
        configureMetalLayerColorspace(for: mode)
        updateDisplayEDRHeadroom(diagnostics.edrHeadroomRatio)
        #if os(macOS)
        guard let handle = mpvHandle else { return }
        applyToneMappingOptions(mode, on: handle)
        #endif
    }

    public func setAspectMode(_ mode: FramaAspectMode) {
        aspectMode = mode
        #if os(macOS)
        guard let handle = mpvHandle else { return }
        applyAspectModeOptions(mode, on: handle)
        #endif
    }

    public func setAudioOnlyBackgroundMode(_ enabled: Bool) {
        guard isAudioOnlyBackground != enabled else { return }
        isAudioOnlyBackground = enabled
        #if os(macOS)
        guard let handle = mpvHandle else { return }
        _ = mpv_set_property_string(handle, "vid", enabled ? "no" : "auto")
        #elseif os(iOS)
        iosFFmpegBackend?.setAudioOnlyBackgroundMode(enabled)
        #else
        if let tracks = pipCompanionPlayer.currentItem?.tracks {
            for itemTrack in tracks where itemTrack.assetTrack?.mediaType == .video {
                itemTrack.isEnabled = !enabled
            }
        }
        #endif
    }

    public func recoverForegroundRenderingIfNeeded() {
        #if os(iOS)
        iosFFmpegBackend?.recoverForegroundRenderingIfNeeded()
        #endif
    }

    public func captureLosslessFrame(
        titlePrefix: String,
        directory: URL? = nil,
        includeSubtitles: Bool = true
    ) throws -> URL {
        let picturesBase = directory
            ?? FileManager.default.urls(for: .picturesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        let outDir = directory != nil ? picturesBase : picturesBase.appendingPathComponent("Frama", isDirectory: true)
        try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)

        let sanitizedTitle = titlePrefix
            .replacingOccurrences(of: #"[^\p{Han}A-Za-z0-9_-]+"#, with: "_", options: .regularExpression)
            .trimmingCharacters(in: CharacterSet(charactersIn: "_"))
        let safePrefix = sanitizedTitle.isEmpty ? "Frame" : sanitizedTitle
        let totalMs = max(0, Int((currentTimeSec * 1000.0).rounded()))
        let totalSec = totalMs / 1000
        let fracMs = totalMs % 1000
        screenshotSequenceCounter &+= 1
        let timecode = String(
            format: "%02d-%02d-%02d-%03d_%02llu",
            totalSec / 3600,
            (totalSec % 3600) / 60,
            totalSec % 60,
            fracMs,
            screenshotSequenceCounter % 100
        )
        let outURL = outDir.appendingPathComponent("Frama_\(safePrefix)_\(timecode).png")

        #if os(macOS)
        if macPlaybackOwner != .avPictureInPicture, let handle = mpvHandle {
            // Prefer `screenshot-raw` via `mpv_command_ret` + Apple CoreGraphics PNG encoding:
            // Works on ALL containers (.mkv/.ts/.mp4/HLS) at full 4K source resolution WITH libass subtitles,
            // requiring ZERO FFmpeg encoders in our minimal LGPL FramaMpvDynamic binary (`[A7-P2-07]`)!
            let rawModes = includeSubtitles ? ["subtitles", "video", "window"] : ["video", "window"]
            for mode in rawModes {
                if let pngData = captureMpvRawScreenshotPNG(mode: mode, on: handle) {
                    try pngData.write(to: outURL, options: .atomic)
                    return outURL
                }
            }
            for mode in rawModes {
                if (try? command(["screenshot-to-file", outURL.path, mode], on: handle)) != nil,
                   FileManager.default.fileExists(atPath: outURL.path)
                {
                    return outURL
                }
            }
        }
        // Fallback for PiP handoff OR when VideoToolbox zero-copy frame has not completed mpv software readback:
        // extract exact video frame via AVAssetImageGenerator when compatible; NEVER render an empty framebufferOnly black layer!
        let fallbackAsset: AVAsset? = {
            if let itemAsset = pipCompanionPlayer.currentItem?.asset {
                return itemAsset
            }
            if let req = activeMediaRequest {
                if !req.httpHeaders.isEmpty && !req.streamURL.isFileURL {
                    return AVURLAsset(url: req.streamURL, options: ["AVURLAssetHTTPHeaderFieldsKey": req.httpHeaders])
                }
                return AVURLAsset(url: req.streamURL)
            }
            return nil
        }()
        if let asset = fallbackAsset {
            let generator = AVAssetImageGenerator(asset: asset)
            generator.appliesPreferredTrackTransform = true
            generator.requestedTimeToleranceBefore = .zero
            generator.requestedTimeToleranceAfter = .zero
            let targetCM = CMTime(seconds: max(0, currentTimeSec), preferredTimescale: 600)
            if let cgImg = try? generator.copyCGImage(at: targetCM, actualTime: nil) {
                let bitmapRep = NSBitmapImageRep(cgImage: cgImg)
                if let pngData = bitmapRep.representation(using: .png, properties: [:]) {
                    try pngData.write(to: outURL, options: .atomic)
                    return outURL
                }
            }
        }
        throw NSError(domain: "FramaPlayerKit", code: -5, userInfo: [
            NSLocalizedDescriptionKey: "当前视频帧正在初始化硬件缓冲，请待画面播放后重试截帧",
        ])
        #else
        throw NSError(domain: "FramaPlayerKit", code: -4, userInfo: [
            NSLocalizedDescriptionKey: "桌面无损截帧仅在 macOS 客户端支持",
        ])
        #endif
    }

    /// Non-blocking async lossless frame capture for UI actions (`⌘S`): captures raw pixel bytes quickly
    /// and moves 4K CGImage construction, PNG encoding & atomic disk write completely off `@MainActor` (`[CD-02]`),
    /// using millisecond + monotonic counter filenames so rapid consecutive shots NEVER overwrite each other!
    public func captureLosslessFrameAsync(
        titlePrefix: String,
        directory: URL? = nil,
        includeSubtitles: Bool = true
    ) async throws -> URL {
        #if os(macOS)
        let picturesBase = directory
            ?? FileManager.default.urls(for: .picturesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        let outDir = directory != nil ? picturesBase : picturesBase.appendingPathComponent("Frama", isDirectory: true)
        try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)

        let sanitizedTitle = titlePrefix
            .replacingOccurrences(of: #"[^\p{Han}A-Za-z0-9_-]+"#, with: "_", options: .regularExpression)
            .trimmingCharacters(in: CharacterSet(charactersIn: "_"))
        let safePrefix = sanitizedTitle.isEmpty ? "Frama" : String(sanitizedTitle.prefix(40))
        let totalMs = max(0, Int((currentTimeSec * 1000.0).rounded()))
        let totalSec = totalMs / 1000
        let fracMs = totalMs % 1000
        screenshotSequenceCounter &+= 1
        let timecode = String(
            format: "%02d-%02d-%02d-%03d_%02llu",
            totalSec / 3600,
            (totalSec % 3600) / 60,
            totalSec % 60,
            fracMs,
            screenshotSequenceCounter % 100
        )
        let outURL = outDir.appendingPathComponent("Frama_\(safePrefix)_\(timecode).png")

        if macPlaybackOwner != .avPictureInPicture, let handle = mpvHandle {
            let rawModes = includeSubtitles ? ["subtitles", "video", "window"] : ["video", "window"]
            for mode in rawModes {
                if let rawFrame = captureMpvRawScreenshotBuffer(mode: mode, on: handle) {
                    try await Task.detached(priority: .userInitiated) {
                        guard let pngData = Self.encodeRawScreenshotBufferToPNG(rawFrame) else {
                            throw NSError(domain: "FramaPlayerKit", code: -6, userInfo: [
                                NSLocalizedDescriptionKey: "无法编码无损 PNG 图像",
                            ])
                        }
                        try pngData.write(to: outURL, options: .atomic)
                    }.value
                    return outURL
                }
            }
            for mode in rawModes {
                if (try? command(["screenshot-to-file", outURL.path, mode], on: handle)) != nil,
                   FileManager.default.fileExists(atPath: outURL.path)
                {
                    return outURL
                }
            }
        }

        let fallbackAsset: AVAsset? = {
            if let itemAsset = pipCompanionPlayer.currentItem?.asset {
                return itemAsset
            }
            if let req = activeMediaRequest {
                if !req.httpHeaders.isEmpty && !req.streamURL.isFileURL {
                    return AVURLAsset(url: req.streamURL, options: ["AVURLAssetHTTPHeaderFieldsKey": req.httpHeaders])
                }
                return AVURLAsset(url: req.streamURL)
            }
            return nil
        }()
        if let asset = fallbackAsset {
            let targetCM = CMTime(seconds: max(0, currentTimeSec), preferredTimescale: 600)
            let generator = AVAssetImageGenerator(asset: asset)
            generator.appliesPreferredTrackTransform = true
            generator.requestedTimeToleranceBefore = .zero
            generator.requestedTimeToleranceAfter = .zero
            if let (cgImg, _) = try? await generator.image(at: targetCM) {
                try await Task.detached(priority: .userInitiated) {
                    let bitmapRep = NSBitmapImageRep(cgImage: cgImg)
                    guard let pngData = bitmapRep.representation(using: .png, properties: [:]) else {
                        throw NSError(domain: "FramaPlayerKit", code: -6, userInfo: [
                            NSLocalizedDescriptionKey: "无法编码无损 PNG 图像",
                        ])
                    }
                    try pngData.write(to: outURL, options: .atomic)
                }.value
                return outURL
            }
        }
        throw NSError(domain: "FramaPlayerKit", code: -5, userInfo: [
            NSLocalizedDescriptionKey: "当前视频帧正在初始化硬件缓冲，请待画面播放后重试截帧",
        ])
        #else
        throw NSError(domain: "FramaPlayerKit", code: -4, userInfo: [
            NSLocalizedDescriptionKey: "桌面无损截帧仅在 macOS 客户端支持",
        ])
        #endif
    }

    #if os(macOS)
    private struct RawMpvScreenshotBuffer: Sendable {
        let width: Int
        let height: Int
        let strideBytes: Int
        let formatName: String
        let pixelData: Data
    }

    private func captureMpvRawScreenshotBuffer(mode: String, on handle: OpaquePointer) -> RawMpvScreenshotBuffer? {
        let args = ["screenshot-raw", mode]
        var cStrings: [UnsafeMutablePointer<CChar>?] = args.map { strdup($0) }
        cStrings.append(nil)
        defer {
            for ptr in cStrings where ptr != nil {
                free(ptr)
            }
        }

        var resultNode = mpv_node()
        let rc = cStrings.withUnsafeBufferPointer { buffer -> Int32 in
            var constPtrs: [UnsafePointer<CChar>?] = buffer.map { UnsafePointer($0) }
            return constPtrs.withUnsafeMutableBufferPointer { mutableBuffer in
                mpv_command_ret(handle, mutableBuffer.baseAddress, &resultNode)
            }
        }
        guard rc >= 0 else { return nil }
        defer { mpv_free_node_contents(&resultNode) }

        guard resultNode.format == MPV_FORMAT_NODE_MAP,
              let listPtr = resultNode.u.list
        else {
            return nil
        }
        let map = listPtr.pointee
        guard map.num > 0, let keys = map.keys, let values = map.values else { return nil }

        var width = 0
        var height = 0
        var strideBytes = 0
        var formatName = "bgr0"
        var pixelData: Data?

        for idx in 0..<Int(map.num) {
            guard let keyCStr = keys[idx] else { continue }
            let key = String(cString: keyCStr)
            let val = values[idx]
            switch key {
            case "w" where val.format == MPV_FORMAT_INT64:
                width = Int(val.u.int64)
            case "h" where val.format == MPV_FORMAT_INT64:
                height = Int(val.u.int64)
            case "stride" where val.format == MPV_FORMAT_INT64:
                strideBytes = Int(val.u.int64)
            case "format" where val.format == MPV_FORMAT_STRING:
                if let s = val.u.string {
                    formatName = String(cString: s).lowercased()
                }
            case "data" where val.format == MPV_FORMAT_BYTE_ARRAY:
                if let baPtr = val.u.ba, let rawBytes = baPtr.pointee.data, baPtr.pointee.size > 0 {
                    pixelData = Data(bytes: rawBytes, count: baPtr.pointee.size)
                }
            default:
                break
            }
        }

        guard width > 0,
              height > 0,
              strideBytes >= width * 4,
              let rawData = pixelData,
              rawData.count >= strideBytes * height
        else {
            return nil
        }
        return RawMpvScreenshotBuffer(
            width: width,
            height: height,
            strideBytes: strideBytes,
            formatName: formatName,
            pixelData: rawData
        )
    }

    private nonisolated static func encodeRawScreenshotBufferToPNG(_ buffer: RawMpvScreenshotBuffer) -> Data? {
        guard let provider = CGDataProvider(data: buffer.pixelData as CFData) else {
            return nil
        }

        let bitmapInfo: CGBitmapInfo
        switch buffer.formatName {
        case "bgra":
            bitmapInfo = CGBitmapInfo(rawValue: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue)
        case "rgba":
            bitmapInfo = CGBitmapInfo(rawValue: CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.premultipliedLast.rawValue)
        case "rgb0":
            bitmapInfo = CGBitmapInfo(rawValue: CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.noneSkipLast.rawValue)
        default: // "bgr0" (libmpv native 32-bit raw screenshot layout)
            bitmapInfo = CGBitmapInfo(rawValue: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.noneSkipFirst.rawValue)
        }

        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        guard let cgImage = CGImage(
            width: buffer.width,
            height: buffer.height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: buffer.strideBytes,
            space: colorSpace,
            bitmapInfo: bitmapInfo,
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        ) else {
            return nil
        }
        let rep = NSBitmapImageRep(cgImage: cgImage)
        return rep.representation(using: .png, properties: [:])
    }

    private func captureMpvRawScreenshotPNG(mode: String, on handle: OpaquePointer) -> Data? {
        guard let rawFrame = captureMpvRawScreenshotBuffer(mode: mode, on: handle) else { return nil }
        return Self.encodeRawScreenshotBufferToPNG(rawFrame)
    }
    #endif

    // MARK: - Deterministic & Non-Blocking Teardown

    /// Wait for any in-flight `mpv_terminate_destroy` teardown so a reused engine instance
    /// NEVER binds a new Vulkan/Metal swapchain onto `renderMetalLayer` (`wid`) concurrently (`[C11-P1-03, C12-P2-01]`)!
    public func awaitPendingShutdownIfNeeded() async {
        while let inFlight = pendingTeardownTask {
            let observedSeq = pendingTeardownSequence
            await inFlight.value
            if pendingTeardownSequence == observedSeq {
                pendingTeardownTask = nil
                break
            }
        }
    }

    public func shutdown() {
        prepareShutdownResetState()
        #if os(macOS)
        let (capturedHandle, capturedWakeup) = detachActiveMpvSession()
        guard capturedHandle != nil || capturedWakeup != nil else { return }
        let priorTask = pendingTeardownTask
        pendingTeardownSequence &+= 1
        let capturedSeq = pendingTeardownSequence
        let keepAliveLayer = renderMetalLayer
        let rawHandle = capturedHandle.map { UInt(bitPattern: $0) } ?? 0
        let rawWakeup = capturedWakeup.map { UInt(bitPattern: $0) } ?? 0
        let task = Task { @MainActor [weak self] in
            await priorTask?.value
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                DispatchQueue.global(qos: .userInitiated).async {
                    if rawHandle != 0, let ptr = OpaquePointer(bitPattern: rawHandle) {
                        mpv_terminate_destroy(ptr)
                        Self.adjustLiveHandleCount(-1)
                    }
                    if rawWakeup != 0, let boxPtr = UnsafeMutableRawPointer(bitPattern: rawWakeup) {
                        Unmanaged<WakeupBridgeBox>.fromOpaque(boxPtr).release()
                    }
                    cont.resume()
                }
            }
            _ = keepAliveLayer
            if self?.pendingTeardownSequence == capturedSeq {
                self?.pendingTeardownTask = nil
            }
        }
        pendingTeardownTask = task
        #elseif os(iOS)
        iosFFmpegBackend?.shutdown()
        #endif
    }

    /// Non-blocking async teardown that moves potentially blocking C teardown off `@MainActor`.
    public func shutdownAsync() async {
        prepareShutdownResetState()
        #if os(macOS)
        let (capturedHandle, capturedWakeup) = detachActiveMpvSession()
        if capturedHandle == nil && capturedWakeup == nil {
            await awaitPendingShutdownIfNeeded()
            return
        }
        let priorTask = pendingTeardownTask
        pendingTeardownSequence &+= 1
        let capturedSeq = pendingTeardownSequence
        let keepAliveLayer = renderMetalLayer
        let rawHandle = capturedHandle.map { UInt(bitPattern: $0) } ?? 0
        let rawWakeup = capturedWakeup.map { UInt(bitPattern: $0) } ?? 0
        let task = Task { @MainActor [weak self] in
            await priorTask?.value
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                DispatchQueue.global(qos: .userInitiated).async {
                    if rawHandle != 0, let ptr = OpaquePointer(bitPattern: rawHandle) {
                        mpv_terminate_destroy(ptr)
                        Self.adjustLiveHandleCount(-1)
                    }
                    if rawWakeup != 0, let boxPtr = UnsafeMutableRawPointer(bitPattern: rawWakeup) {
                        Unmanaged<WakeupBridgeBox>.fromOpaque(boxPtr).release()
                    }
                    cont.resume()
                }
            }
            _ = keepAliveLayer
            if self?.pendingTeardownSequence == capturedSeq {
                self?.pendingTeardownTask = nil
            }
        }
        pendingTeardownTask = task
        await awaitPendingShutdownIfNeeded()
        #elseif os(iOS)
        await iosFFmpegBackend?.shutdownAsync()
        #endif
    }

    private func allocateSyntheticSubtitleTrackID() -> Int {
        let currentMax = subtitleTracks.map(\.mpvTrackID).max() ?? 999
        let allocated = max(nextSyntheticSubtitleTrackID, currentMax + 1)
        nextSyntheticSubtitleTrackID = allocated + 1
        return allocated
    }

    private func prepareShutdownResetState() {
        isShuttingDown = true
        macPlaybackOwner = .mpv
        pipHandoffGeneration &+= 1
        desiredPlayIntentDuringPiPHandoff = false
        canEnterSystemPiPOnDemand = false
        isAudioOnlyBackground = false
        activeMediaRequest = nil
        pendingRememberedSelection = nil
        nextSyntheticSubtitleTrackID = 1000
        sleepPreventer.releaseAssertion()
        localMountedSubtitles.removeAll()
        for tempFile in stagedTempSubtitleFiles {
            try? FileManager.default.removeItem(at: tempFile)
        }
        stagedTempSubtitleFiles.removeAll()
        externalCueTable.removeAll()
        #if os(macOS)
        geometryRefreshTask?.cancel()
        geometryRefreshTask = nil
        deferredLoadRequestAfterTeardown = nil
        deferredLoadSequence &+= 1
        queuedMpvLoadGenerations.removeAll()
        mpvGenerationByPlaylistEntryID.removeAll()
        activeMpvFileGeneration = 0
        pendingExternalSubtitles.removeAll()
        macPiPMediaSelectionTask?.cancel()
        macPiPMediaSelectionTask = nil
        teardownMacPiPObservers()
        #endif
        pipCompanionPlayer.pause()
        pipCompanionPlayer.replaceCurrentItem(with: nil)

        #if os(iOS)
        iosLoadGeneration &+= 1
        externalSubtitleLoadTask?.cancel()
        externalSubtitleLoadTask = nil
        iosEmbeddedSubtitleTracks.removeAll()
        avExternalTracks.removeAll()
        #elseif os(tvOS)
        externalSubtitleLoadTask?.cancel()
        externalSubtitleLoadTask = nil
        avStatusObservation?.invalidate()
        avStatusObservation = nil
        avTimeControlObservation?.invalidate()
        avTimeControlObservation = nil
        avAudibleOptionsByID.removeAll()
        avLegibleOptionsByID.removeAll()
        avExternalTracks.removeAll()
        if let obs = avTimeObserver {
            pipCompanionPlayer.removeTimeObserver(obs)
            avTimeObserver = nil
        }
        if let endObs = avEndObserver {
            NotificationCenter.default.removeObserver(endObs)
            avEndObserver = nil
        }
        if let failObs = avFailedObserver {
            NotificationCenter.default.removeObserver(failObs)
            avFailedObserver = nil
        }
        #endif

        state = .idle
        currentTimeSec = 0
        durationSec = 0
        bufferedTimeSec = 0
        audioTracks = []
        subtitleTracks = []
        selectedAudioTrackID = nil
        selectedSubtitleTrackID = nil
        currentSubtitleText = ""
        currentSubtitleBitmap = nil
        isTemporaryHold2x = false
    }

    public nonisolated static func decodeSubtitleText(from data: Data) -> String? {
        if let utf8 = String(data: data, encoding: .utf8) {
            return utf8
        }
        let hasUTF16BOM = data.count >= 2 && (
            (data[0] == 0xFF && data[1] == 0xFE) || (data[0] == 0xFE && data[1] == 0xFF)
        )
        if hasUTF16BOM, let utf16 = String(data: data, encoding: .unicode) {
            return utf16
        }
        let gb18030 = String.Encoding(
            rawValue: CFStringConvertEncodingToNSStringEncoding(
                CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue)
            )
        )
        if let decodedGB = String(data: data, encoding: gb18030) {
            return decodedGB
        }
        let big5 = String.Encoding(
            rawValue: CFStringConvertEncodingToNSStringEncoding(
                CFStringEncoding(CFStringEncodings.big5_HKSCS_1999.rawValue)
            )
        )
        if let decodedBig5 = String(data: data, encoding: big5) {
            return decodedBig5
        }
        return String(data: data, encoding: .isoLatin1)
    }

    public nonisolated static func parseSubtitleCues(fromFile fileURL: URL) -> [(start: Double, end: Double, text: String)] {
        let maxSubtitleBytes: Int64 = 12 * 1024 * 1024
        if let attrs = try? FileManager.default.attributesOfItem(atPath: fileURL.path),
           let fileSize = (attrs[.size] as? NSNumber)?.int64Value,
           fileSize > maxSubtitleBytes
        {
            return []
        }
        guard let data = try? Data(contentsOf: fileURL),
              Int64(data.count) <= maxSubtitleBytes,
              let content = decodeSubtitleText(from: data)
        else {
            return []
        }
        return parseSubtitleCues(fromText: content)
    }

    /// Strip ASS `{...}` override blocks while discarding vector drawing coordinate runs (`\p1`...`\p9`)
    /// until `\p0` restores text mode (`[A11-P1-06]`, preventing anime sign masks from rendering `m 0 0 l 100 0`!).
    private nonisolated static func stripASSOverridesAndVectorDrawings(_ raw: String) -> String {
        var output = ""
        output.reserveCapacity(raw.count)
        var inDrawingMode = false
        var cursor = raw.startIndex
        while cursor < raw.endIndex {
            if raw[cursor] == "{",
               let closeIdx = raw[cursor...].firstIndex(of: "}")
            {
                let tagBody = String(raw[raw.index(after: cursor)..<closeIdx])
                // Scan `\p<digit>` tokens (not `\pos`, `\pbo`, etc. — strictly `\p` followed by digit!)
                var tagScan = tagBody.startIndex
                while let pRange = tagBody.range(of: "\\p", range: tagScan..<tagBody.endIndex) {
                    let afterP = pRange.upperBound
                    if afterP < tagBody.endIndex, let digit = tagBody[afterP].wholeNumberValue {
                        inDrawingMode = (digit > 0)
                    }
                    tagScan = afterP
                }
                cursor = raw.index(after: closeIdx)
                continue
            }
            if !inDrawingMode {
                output.append(raw[cursor])
            }
            cursor = raw.index(after: cursor)
        }
        return output
            .replacingOccurrences(of: "\\N", with: "\n")
            .replacingOccurrences(of: "\\n", with: "\n")
            .replacingOccurrences(of: "\\h", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    public nonisolated static func parseSubtitleCues(fromText content: String) -> [(start: Double, end: Double, text: String)] {
        var cues: [(Double, Double, String)] = []
        // Normalize Windows CRLF (`\r\n`) and legacy CR (`\r`) BEFORE splitting by `\n` so
        // `components(separatedBy: .newlines)` NEVER produces phantom empty strings that drop cues (`[C8-P2-06]`)!
        let normalizedContent = content
            .replacingOccurrences(of: "\u{FEFF}", with: "")
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")
        let lines = normalizedContent.components(separatedBy: "\n")

        // Dynamically resolve ASS `[Events]` `Format:` column positions (defaulting to standard 10-column ASS)
        var inEventsSection = false
        var assStartCol = 1
        var assEndCol = 2
        var assTextCol = 9
        var assTotalCols = 10

        var idx = 0
        while idx < lines.count {
            let line = lines[idx].trimmingCharacters(in: .whitespacesAndNewlines)
            if line.hasPrefix("[") && line.hasSuffix("]") {
                inEventsSection = (line.caseInsensitiveCompare("[Events]") == .orderedSame)
                idx += 1
                continue
            }
            if inEventsSection && line.lowercased().hasPrefix("format:") {
                let rawCols = line.dropFirst("format:".count)
                    .components(separatedBy: ",")
                    .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
                if let sIdx = rawCols.firstIndex(of: "start"),
                   let eIdx = rawCols.firstIndex(of: "end"),
                   let tIdx = rawCols.firstIndex(of: "text"),
                   rawCols.count >= 4
                {
                    assStartCol = sIdx
                    assEndCol = eIdx
                    assTextCol = tIdx
                    assTotalCols = rawCols.count
                }
                idx += 1
                continue
            }
            if line.hasPrefix("Dialogue:") {
                let payload = String(line.dropFirst("Dialogue:".count))
                let parts = payload.components(separatedBy: ",")
                if parts.count >= assTotalCols,
                   assStartCol < parts.count,
                   assEndCol < parts.count,
                   assTextCol < parts.count,
                   let s = Self.parseSubtitleTimestamp(parts[assStartCol]),
                   let e = Self.parseSubtitleTimestamp(parts[assEndCol])
                {
                    let rawDialogue = parts[assTextCol...].joined(separator: ",")
                    let cleanText = Self.stripASSOverridesAndVectorDrawings(rawDialogue)
                    if !cleanText.isEmpty {
                        cues.append((s, e, cleanText))
                    }
                }
            } else if line.contains("-->") {
                let rangeParts = line.components(separatedBy: "-->")
                if rangeParts.count == 2,
                   let s = Self.parseSubtitleTimestamp(rangeParts[0]),
                   let e = Self.parseSubtitleTimestamp(rangeParts[1].split(separator: " ").first.map(String.init) ?? rangeParts[1])
                {
                    var textLines: [String] = []
                    idx += 1
                    while idx < lines.count {
                        let subLine = lines[idx].trimmingCharacters(in: .whitespacesAndNewlines)
                        if subLine.isEmpty { break }
                        textLines.append(subLine.replacingOccurrences(of: #"<[^>]+>"#, with: "", options: .regularExpression))
                        idx += 1
                    }
                    if !textLines.isEmpty {
                        cues.append((s, e, textLines.joined(separator: "\n")))
                    }
                }
            }
            idx += 1
        }
        return cues
    }

    private func updateActiveExternalSubtitleCue(at playbackSec: Double, forTrackID trackID: Int) {
        guard let cues = externalCueTable[trackID], !cues.isEmpty else {
            currentSubtitleText = ""
            return
        }
        let effectiveTime = playbackSec - subtitleDelaySec
        var activeLines: [String] = []
        for cue in cues where effectiveTime >= cue.start && effectiveTime <= cue.end {
            if !activeLines.contains(cue.text) {
                activeLines.append(cue.text)
            }
        }
        currentSubtitleText = activeLines.joined(separator: "\n")
    }

    private nonisolated static func parseSubtitleTimestamp(_ text: String) -> Double? {
        let normalized = text
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: ",", with: ".")
        let comps = normalized.components(separatedBy: ":")
        if comps.count == 3,
           let h = Double(comps[0]),
           let m = Double(comps[1]),
           let s = Double(comps[2])
        {
            return h * 3600 + m * 60 + s
        }
        if comps.count == 2,
           let m = Double(comps[0]),
           let s = Double(comps[1])
        {
            return m * 60 + s
        }
        return nil
    }

    // MARK: - macOS Dynamic libmpv Backend

    #if os(macOS)
    private func detachActiveMpvSession() -> (OpaquePointer?, UnsafeMutableRawPointer?) {
        let capturedHandle = mpvHandle
        let capturedWakeup = retainedWakeupPtr
        mpvHandle = nil
        retainedWakeupPtr = nil

        if let rawBox = capturedWakeup {
            let box = Unmanaged<WakeupBridgeBox>.fromOpaque(rawBox).takeUnretainedValue()
            box.cancelAndDetach()
        }
        if let handle = capturedHandle {
            mpv_set_wakeup_callback(handle, nil, nil)
        }
        return (capturedHandle, capturedWakeup)
    }

    private func ensureInitialized() throws -> OpaquePointer {
        if let existing = mpvHandle, !isShuttingDown {
            return existing
        }
        isShuttingDown = false
        guard let handle = mpv_create() else {
            throw NSError(domain: "FramaPlayerKit", code: -1, userInfo: [
                NSLocalizedDescriptionKey: "无法创建 FramaMpvDynamic (LGPL) 播放引擎实例",
            ])
        }
        Self.adjustLiveHandleCount(1)

        if isHeadless {
            _ = mpv_set_option_string(handle, "vo", "null")
            _ = mpv_set_option_string(handle, "ao", "null")
        } else {
            // Bind strictly to engine's own persistent `renderMetalLayer` (zero dangling wid risk!)
            var wid = Int64(Int(bitPattern: Unmanaged.passUnretained(renderMetalLayer).toOpaque()))
            let widStatus = mpv_set_option(handle, "wid", MPV_FORMAT_INT64, &wid)
            if widStatus < 0 {
                FramaLog.warning(FramaLog.player, "mpv wid bind status=\(widStatus)")
            }
            _ = mpv_set_option_string(handle, "vo", "gpu-next")
            _ = mpv_set_option_string(handle, "gpu-api", "vulkan")
            _ = mpv_set_option_string(handle, "gpu-context", "moltenvk")
        }

        _ = mpv_set_option_string(handle, "hwdec", "videotoolbox")
        _ = mpv_set_option_string(handle, "hwdec-codecs", "all")
        _ = mpv_set_option_string(handle, "keep-open", "yes")
        _ = mpv_set_option_string(handle, "ytdl", "no")
        _ = mpv_set_option_string(handle, "terminal", "no")
        _ = mpv_set_option_string(handle, "msg-level", "all=warn")
        _ = mpv_set_option_string(handle, "embeddedfonts", "yes")
        _ = mpv_set_option_string(handle, "sub-ass", "yes")
        _ = mpv_set_option_string(handle, "sub-auto", "fuzzy")
        _ = mpv_set_option_string(handle, "sub-visibility", suppressNativeTextSubtitles ? "no" : "yes")
        _ = mpv_set_option_string(handle, "sub-font", "PingFang SC")
        _ = mpv_set_option_string(handle, "sub-font-size", "36")
        let initialMarginY = max(22, min(220, Int((lastSubtitleBottomClearancePt * 720.0 / max(204.0, lastSubtitleViewportHeightPt)).rounded())))
        _ = mpv_set_option_string(handle, "sub-margin-y", "\(initialMarginY)")
        _ = mpv_set_option_string(handle, "hr-seek", "yes")
        _ = mpv_set_option_string(handle, "cache", "yes")
        _ = mpv_set_option_string(handle, "demuxer-max-bytes", "160MiB")
        _ = mpv_set_option_string(handle, "demuxer-max-back-bytes", "48MiB")
        _ = mpv_set_option_string(handle, "audio-pitch-correction", "yes")
        _ = mpv_set_option_string(handle, "network-timeout", "20")

        let initErr = mpv_initialize(handle)
        guard initErr >= 0 else {
            mpv_terminate_destroy(handle)
            Self.adjustLiveHandleCount(-1)
            throw NSError(domain: "FramaPlayerKit", code: Int(initErr), userInfo: [
                NSLocalizedDescriptionKey: "初始化视频渲染管线失败 (code=\(initErr))",
            ])
        }

        mpv_observe_property(handle, 1, "time-pos", MPV_FORMAT_DOUBLE)
        mpv_observe_property(handle, 2, "duration", MPV_FORMAT_DOUBLE)
        mpv_observe_property(handle, 3, "pause", MPV_FORMAT_FLAG)
        mpv_observe_property(handle, 4, "paused-for-cache", MPV_FORMAT_FLAG)
        mpv_observe_property(handle, 5, "eof-reached", MPV_FORMAT_FLAG)
        mpv_observe_property(handle, 6, "demuxer-cache-time", MPV_FORMAT_DOUBLE)
        mpv_observe_property(handle, 7, "sub-text", MPV_FORMAT_STRING)
        mpv_observe_property(handle, 8, "track-list/count", MPV_FORMAT_INT64)
        mpv_observe_property(handle, 9, "hwdec-current", MPV_FORMAT_STRING)
        mpv_observe_property(handle, 10, "aid", MPV_FORMAT_INT64)
        mpv_observe_property(handle, 11, "sid", MPV_FORMAT_INT64)

        // Retain wakeup bridge box (+1) for C callback lifetime; released ONLY after mpv_terminate_destroy
        let box = WakeupBridgeBox(engine: self)
        let retainedRaw = Unmanaged.passRetained(box).toOpaque()
        self.retainedWakeupPtr = retainedRaw

        mpv_set_wakeup_callback(
            handle,
            { ctx in
                guard let ctx else { return }
                // Take an ARC-managed strong reference to `WakeupBridgeBox` immediately while the C callback
                // is guaranteed live (before `mpv_terminate_destroy` can release the +1 Unmanaged retain).
                // Queued main-queue closures therefore hold a valid ARC reference and NEVER dereference raw pointers!
                let box = Unmanaged<WakeupBridgeBox>.fromOpaque(ctx).takeUnretainedValue()
                box.lock.lock()
                let isCancelled = box.cancelled
                box.lock.unlock()
                guard !isCancelled else { return }
                DispatchQueue.main.async { [box] in
                    box.lock.lock()
                    let activeEngine = box.cancelled ? nil : box.engine
                    box.lock.unlock()
                    guard let activeEngine else { return }
                    MainActor.assumeIsolated {
                        activeEngine.drainMpvEvents()
                    }
                }
            },
            retainedRaw
        )

        // Synchronize live Swift transport properties onto any newly created `mpv_handle` (`[C7-P2-01]`)!
        var muteFlag: Int32 = isMuted ? 1 : 0
        _ = mpv_set_property(handle, "mute", MPV_FORMAT_FLAG, &muteFlag)
        var volVal = volumePercent
        _ = mpv_set_property(handle, "volume", MPV_FORMAT_DOUBLE, &volVal)
        var spdVal = playbackSpeed
        _ = mpv_set_property(handle, "speed", MPV_FORMAT_DOUBLE, &spdVal)
        if audioDelayMs != 0 {
            var adSec = Double(audioDelayMs) / 1000.0
            _ = mpv_set_property(handle, "audio-delay", MPV_FORMAT_DOUBLE, &adSec)
        }
        if abs(subtitleDelaySec) > 0.001 {
            var sdSec = subtitleDelaySec
            _ = mpv_set_property(handle, "sub-delay", MPV_FORMAT_DOUBLE, &sdSec)
        }

        self.mpvHandle = handle
        return handle
    }

    private func loadViaMpvDynamic(_ request: FramaMediaLoadRequest) throws {
        let handle = try ensureInitialized()
        mpvLoadGeneration &+= 1
        let thisGen = mpvLoadGeneration
        queuedMpvLoadGenerations.append(thisGen)
        pendingExternalSubtitles.removeAll { $0.generation < thisGen }
        pendingExternalSubtitles.append(contentsOf: request.externalSubtitles.map {
            (generation: thisGen, label: $0.label, language: $0.language, url: $0.url, shouldSelect: false)
        })
        if !deferredLocalSubtitlesAfterTeardown.isEmpty {
            let deferredSubs = deferredLocalSubtitlesAfterTeardown
            deferredLocalSubtitlesAfterTeardown.removeAll()
            pendingExternalSubtitles.append(contentsOf: deferredSubs.map {
                (generation: thisGen, label: $0.label, language: "本地", url: $0.url, shouldSelect: true)
            })
        }

        // Explicitly reset underlying mpv audio/subtitle sync offsets on every new media load (`[A8-P1-04]`)
        var zeroVal: Double = 0.0
        _ = mpv_set_property(handle, "sub-delay", MPV_FORMAT_DOUBLE, &zeroVal)
        _ = mpv_set_property(handle, "audio-delay", MPV_FORMAT_DOUBLE, &zeroVal)

        applyToneMappingOptions(request.toneMappingMode, on: handle)
        applyAspectModeOptions(request.aspectMode, on: handle)
        applyMpvSubtitleBackdropStyle(subtitleBackdropBoxEnabled, on: handle)
        applyMpvSubtitleMargins(on: handle)
        _ = mpv_set_property_string(handle, "sub-ass", request.enableAssLibass ? "yes" : "no")
        _ = mpv_set_property_string(handle, "sub-scale", String(format: "%.2f", request.subtitleScale))

        if !request.httpHeaders.isEmpty && !request.streamURL.isFileURL {
            let headerLines = request.httpHeaders
                .map { "\($0.key): \($0.value.replacingOccurrences(of: ",", with: "\\,"))" }
                .joined(separator: ",")
            _ = mpv_set_property_string(handle, "http-header-fields", headerLines)
        } else {
            _ = mpv_set_property_string(handle, "http-header-fields", "")
        }

        if request.startPositionSec > 0.25 {
            _ = mpv_set_property_string(handle, "start", String(format: "+%.2f", request.startPositionSec))
        } else {
            _ = mpv_set_property_string(handle, "start", "none")
        }

        let startPaused = deferredPauseIntentDuringTeardown
        deferredPauseIntentDuringTeardown = false
        var pauseFlag: Int32 = startPaused ? 1 : 0
        _ = mpv_set_property(handle, "pause", MPV_FORMAT_FLAG, &pauseFlag)

        let urlString = request.streamURL.isFileURL ? request.streamURL.path : request.streamURL.absoluteString
        do {
            // Capture deterministic `playlist_entry_id` returned synchronously by libmpv `loadfile` (`[C-P1-3]`)!
            if let returnedEntryID = try loadfileReturningEntryID(urlString, on: handle) {
                mpvGenerationByPlaylistEntryID[returnedEntryID] = thisGen
                queuedMpvLoadGenerations.removeAll { $0 == thisGen }
            }
        } catch {
            // Roll back queued generation immediately on `loadfile` failure so subsequent loads never skew!
            queuedMpvLoadGenerations.removeAll { $0 == thisGen }
            throw error
        }

        if startPaused {
            state = .paused
            sleepPreventer.update(for: .paused)
        } else if isHeadless && state == .loading {
            state = .playing
        }
    }

    private func loadfileReturningEntryID(_ urlString: String, on handle: OpaquePointer) throws -> Int64? {
        let args = ["loadfile", urlString, "replace"]
        var cStrings: [UnsafeMutablePointer<CChar>?] = args.map { strdup($0) }
        cStrings.append(nil)
        defer {
            for ptr in cStrings where ptr != nil {
                free(ptr)
            }
        }
        var resultNode = mpv_node()
        let status = cStrings.withUnsafeBufferPointer { buffer -> Int32 in
            var constPtrs: [UnsafePointer<CChar>?] = buffer.map { UnsafePointer($0) }
            return constPtrs.withUnsafeMutableBufferPointer { mutableBuffer in
                mpv_command_ret(handle, mutableBuffer.baseAddress, &resultNode)
            }
        }
        if status < 0 {
            let errMsg = String(cString: mpv_error_string(status))
            throw NSError(domain: "FramaPlayerKit", code: Int(status), userInfo: [
                NSLocalizedDescriptionKey: FramaRedactor.redactText("播放指令执行失败：\(errMsg)"),
            ])
        }
        defer { mpv_free_node_contents(&resultNode) }
        if resultNode.format == MPV_FORMAT_NODE_MAP, let listPtr = resultNode.u.list {
            let map = listPtr.pointee
            if map.num > 0, let keys = map.keys, let values = map.values {
                for idx in 0..<Int(map.num) {
                    guard let kPtr = keys[idx] else { continue }
                    if String(cString: kPtr) == "playlist_entry_id", values[idx].format == MPV_FORMAT_INT64 {
                        return values[idx].u.int64
                    }
                }
            }
        }
        return nil
    }

    private func applyToneMappingOptions(_ mode: FramaToneMappingMode, on handle: OpaquePointer) {
        switch mode {
        case .edr:
            _ = mpv_set_property_string(handle, "target-colorspace-hint", "yes")
            _ = mpv_set_property_string(handle, "target-prim", "auto")
            _ = mpv_set_property_string(handle, "target-trc", "auto")
            _ = mpv_set_property_string(handle, "tone-mapping", "bt.2446a")
            _ = mpv_set_property_string(handle, "hdr-compute-peak", "yes")
        case .bt2020:
            _ = mpv_set_property_string(handle, "target-colorspace-hint", "yes")
            _ = mpv_set_property_string(handle, "target-prim", "auto")
            _ = mpv_set_property_string(handle, "target-trc", "auto")
            _ = mpv_set_property_string(handle, "tone-mapping", "st2094-40")
            _ = mpv_set_property_string(handle, "hdr-compute-peak", "yes")
        case .sdr:
            _ = mpv_set_property_string(handle, "target-colorspace-hint", "no")
            _ = mpv_set_property_string(handle, "target-prim", "bt.709")
            _ = mpv_set_property_string(handle, "target-trc", "srgb")
            _ = mpv_set_property_string(handle, "tone-mapping", "spline")
        }
    }

    private func applyMpvSubtitleBackdropStyle(_ enabled: Bool, on handle: OpaquePointer) {
        // In libmpv, `--sub-shadow-color` is an alias for `--sub-back-color`:
        // NEVER set `#00000000` when `enabled == false` or outline-and-shadow drops shadow to invisible (`[B-P1-01]`)!
        // When `enabled == true`, use comfortable `4.5` box padding with zero drop-shadow offset (`[R11-B-P1-1]`).
        _ = mpv_set_property_string(handle, "sub-border-style", enabled ? "background-box" : "outline-and-shadow")
        _ = mpv_set_property_string(handle, "sub-back-color", enabled ? "#7E08080D" : "#CC08080C")
        _ = mpv_set_property_string(handle, "sub-border-size", enabled ? "4.5" : "2.2")
        _ = mpv_set_property_string(handle, "sub-border-color", "#E608080C")
        _ = mpv_set_property_string(handle, "sub-shadow-offset", enabled ? "0" : "1.6")
    }

    private func applyAspectModeOptions(_ mode: FramaAspectMode, on handle: OpaquePointer) {
        switch mode {
        case .fit:
            _ = mpv_set_property_string(handle, "keepaspect", "yes")
            _ = mpv_set_property_string(handle, "panscan", "0.0")
            _ = mpv_set_property_string(handle, "video-aspect-override", "-1")
        case .fill:
            _ = mpv_set_property_string(handle, "keepaspect", "yes")
            _ = mpv_set_property_string(handle, "panscan", "1.0")
            _ = mpv_set_property_string(handle, "video-aspect-override", "-1")
        case .widescreen16x9:
            _ = mpv_set_property_string(handle, "keepaspect", "yes")
            _ = mpv_set_property_string(handle, "panscan", "0.0")
            _ = mpv_set_property_string(handle, "video-aspect-override", "16:9")
        }
    }

    private func command(_ args: [String], on handle: OpaquePointer) throws {
        var cStrings: [UnsafeMutablePointer<CChar>?] = args.map { strdup($0) }
        cStrings.append(nil)
        defer {
            for ptr in cStrings {
                if let ptr { free(ptr) }
            }
        }
        let status = cStrings.withUnsafeBufferPointer { buf -> Int32 in
            let mutableBase = buf.baseAddress!
            return UnsafeMutablePointer(mutating: mutableBase).withMemoryRebound(
                to: UnsafePointer<CChar>?.self,
                capacity: buf.count
            ) { rebound in
                mpv_command(handle, rebound)
            }
        }
        if status < 0 {
            let errMsg = String(cString: mpv_error_string(status))
            throw NSError(domain: "FramaPlayerKit", code: Int(status), userInfo: [
                NSLocalizedDescriptionKey: FramaRedactor.redactText("播放指令执行失败：\(errMsg)"),
            ])
        }
    }

    private func drainMpvEvents() {
        guard !isShuttingDown, let handle = mpvHandle else { return }
        while !isShuttingDown {
            guard let eventPtr = mpv_wait_event(handle, 0) else { break }
            let event = eventPtr.pointee
            if event.event_id == MPV_EVENT_NONE {
                break
            }
            switch event.event_id {
            case MPV_EVENT_START_FILE:
                if let startPtr = event.data?.assumingMemoryBound(to: mpv_event_start_file.self) {
                    let entryID = startPtr.pointee.playlist_entry_id
                    // Look up exact deterministic `playlist_entry_id` captured from `mpv_command_ret` (NEVER inspect live `path` on historical events `[C-P1-3]`)!
                    let associatedGen: UInt64
                    if let exactGen = mpvGenerationByPlaylistEntryID[entryID] {
                        associatedGen = exactGen
                    } else if !queuedMpvLoadGenerations.isEmpty {
                        associatedGen = queuedMpvLoadGenerations.removeFirst()
                        mpvGenerationByPlaylistEntryID[entryID] = associatedGen
                    } else {
                        associatedGen = mpvLoadGeneration
                        mpvGenerationByPlaylistEntryID[entryID] = associatedGen
                    }
                    activeMpvFileGeneration = associatedGen
                }
            case MPV_EVENT_FILE_LOADED:
                // Reject stale `FILE_LOADED` from a superseded `load(A)` so it NEVER drains `load(B)`'s
                // `pendingExternalSubtitles` or overwrites `B`'s track/state metadata (`[C8-P1-05]`)!
                let eventGen = activeMpvFileGeneration > 0 ? activeMpvFileGeneration : mpvLoadGeneration
                guard eventGen == mpvLoadGeneration else {
                    pendingExternalSubtitles.removeAll { $0.generation <= eventGen }
                    break
                }
                let generationSubs = pendingExternalSubtitles.filter { $0.generation == eventGen }
                pendingExternalSubtitles.removeAll { $0.generation <= eventGen }
                var mountedTargets = Set<String>()
                for ext in generationSubs {
                    let subTarget = ext.url.isFileURL ? ext.url.path : ext.url.absoluteString
                    guard mountedTargets.insert(subTarget).inserted else { continue }
                    let modeFlag = ext.shouldSelect ? "select" : "auto"
                    try? command(
                        ["sub-add", subTarget, modeFlag, ext.label, ext.language ?? "und"],
                        on: handle
                    )
                }
                for queuedSubURL in localMountedSubtitles {
                    let path = queuedSubURL.path
                    // Deduplicate against `generationSubs` so a subtitle dropped before FILE_LOADED never mounts twice (`[C-P2-04]`)
                    guard mountedTargets.insert(path).inserted else { continue }
                    try? command(
                        ["sub-add", path, "select", queuedSubURL.lastPathComponent],
                        on: handle
                    )
                }
                refreshTrackLists()
                refreshChapters(on: handle)
                if selectedSubtitleTrackID == nil,
                   pendingRememberedSelection == nil,
                   let firstExternal = subtitleTracks.first(where: \.isExternal)
                {
                    selectSubtitleTrack(firstExternal.mpvTrackID, userInitiated: false)
                }
                refreshRealtimeDiagnostics()
                let isPaused = getBoolProperty("pause", on: handle) ?? false
                state = isPaused ? .paused : .playing
                sleepPreventer.update(for: state)
            case MPV_EVENT_END_FILE:
                if let endPtr = event.data?.assumingMemoryBound(to: mpv_event_end_file.self) {
                    let endInfo = endPtr.pointee
                    let endedGen = mpvGenerationByPlaylistEntryID.removeValue(forKey: endInfo.playlist_entry_id)
                        ?? activeMpvFileGeneration
                    // Ignore `END_FILE` events emitted by an older superseded playlist entry!
                    guard endedGen == 0 || endedGen == mpvLoadGeneration else {
                        break
                    }
                    if endInfo.reason == MPV_END_FILE_REASON_ERROR {
                        let msg = String(cString: mpv_error_string(endInfo.error))
                        state = .failed(FramaRedactor.redactText("媒体流读取或解码失败：\(msg)"))
                        sleepPreventer.releaseAssertion()
                    } else if endInfo.reason == MPV_END_FILE_REASON_EOF {
                        state = .ended
                        sleepPreventer.releaseAssertion()
                        onPlaybackEnded?()
                    }
                }
            case MPV_EVENT_PROPERTY_CHANGE:
                if let propPtr = event.data?.assumingMemoryBound(to: mpv_event_property.self) {
                    handlePropertyChange(propPtr.pointee, on: handle)
                }
            default:
                break
            }
        }
    }

    private func handlePropertyChange(_ prop: mpv_event_property, on handle: OpaquePointer) {
        guard let namePtr = prop.name else { return }
        let name = String(cString: namePtr)
        switch name {
        case "time-pos":
            guard macPlaybackOwner == .mpv else { break }
            if prop.format == MPV_FORMAT_DOUBLE, let dataPtr = prop.data {
                let val = dataPtr.assumingMemoryBound(to: Double.self).pointee
                if abs(val - currentTimeSec) >= 0.08 {
                    currentTimeSec = max(0, val)
                }
                let now = Date()
                if now.timeIntervalSince(lastFrequentUpdateAt) >= 0.4 {
                    lastFrequentUpdateAt = now
                    onFrequentTimeUpdate?(currentTimeSec)
                }
                if now.timeIntervalSince(lastMilestoneReportAt) >= 12.0 {
                    lastMilestoneReportAt = now
                    refreshRealtimeDiagnostics()
                    onPositionMilestone?(currentTimeSec, !state.isActivePlaying)
                }
            }
        case "duration":
            guard macPlaybackOwner == .mpv else { break }
            if prop.format == MPV_FORMAT_DOUBLE, let dataPtr = prop.data {
                let val = dataPtr.assumingMemoryBound(to: Double.self).pointee
                if val > 0 { durationSec = val }
            }
        case "demuxer-cache-time":
            guard macPlaybackOwner == .mpv else { break }
            if prop.format == MPV_FORMAT_DOUBLE, let dataPtr = prop.data {
                let val = dataPtr.assumingMemoryBound(to: Double.self).pointee
                bufferedTimeSec = max(currentTimeSec, val)
            }
        case "pause":
            if prop.format == MPV_FORMAT_FLAG, let dataPtr = prop.data {
                let paused = dataPtr.assumingMemoryBound(to: Int32.self).pointee != 0
                // While macOS PiP owns playback, mpv is intentionally paused — ignore mpv pause events!
                // Also NEVER overwrite `.failed` with `.paused` (`[CD-01]`)!
                if macPlaybackOwner == .mpv && state != .ended && state != .idle && !state.isFailed {
                    state = paused ? .paused : .playing
                    sleepPreventer.update(for: state)
                }
            }
        case "paused-for-cache":
            guard macPlaybackOwner == .mpv else { break }
            if prop.format == MPV_FORMAT_FLAG, let dataPtr = prop.data {
                let buffering = dataPtr.assumingMemoryBound(to: Int32.self).pointee != 0
                if buffering && state == .playing {
                    state = .buffering
                } else if !buffering && state == .buffering {
                    let paused = getBoolProperty("pause", on: handle) ?? false
                    state = paused ? .paused : .playing
                }
            }
        case "eof-reached":
            if prop.format == MPV_FORMAT_FLAG, let dataPtr = prop.data {
                let eof = dataPtr.assumingMemoryBound(to: Int32.self).pointee != 0
                if eof && state != .ended && !state.isFailed && (activeMpvFileGeneration == 0 || activeMpvFileGeneration == mpvLoadGeneration) {
                    state = .ended
                    sleepPreventer.releaseAssertion()
                    onPlaybackEnded?()
                } else if !eof && state == .ended && macPlaybackOwner == .mpv {
                    let paused = getBoolProperty("pause", on: handle) ?? true
                    state = paused ? .paused : .playing
                    sleepPreventer.update(for: state)
                }
            }
        case "sub-text":
            if prop.format == MPV_FORMAT_STRING, let dataPtr = prop.data {
                let cStrPtr = dataPtr.assumingMemoryBound(to: UnsafePointer<CChar>?.self).pointee
                currentSubtitleText = cStrPtr.map { String(cString: $0) } ?? ""
            }
        case "aid":
            if prop.format == MPV_FORMAT_INT64, let dataPtr = prop.data {
                selectedAudioTrackID = Int(dataPtr.assumingMemoryBound(to: Int64.self).pointee)
            }
        case "sid":
            if prop.format == MPV_FORMAT_INT64, let dataPtr = prop.data {
                selectedSubtitleTrackID = Int(dataPtr.assumingMemoryBound(to: Int64.self).pointee)
            }
        case "track-list/count":
            refreshTrackLists()
        case "hwdec-current":
            refreshRealtimeDiagnostics()
        default:
            break
        }
    }

    public func refreshTrackLists() {
        guard let handle = mpvHandle else { return }
        let count = Int(getInt64Property("track-list/count", on: handle) ?? 0)
        var audios: [FramaPlayerTrack] = []
        var subs: [FramaPlayerTrack] = []

        for idx in 0..<count {
            let prefix = "track-list/\(idx)"
            guard let typeStr = getStringProperty("\(prefix)/type", on: handle) else { continue }
            let mpvID = Int(getInt64Property("\(prefix)/id", on: handle) ?? Int64(idx + 1))
            let title = getStringProperty("\(prefix)/title", on: handle)
            let lang = getStringProperty("\(prefix)/lang", on: handle)
            let codec = getStringProperty("\(prefix)/codec", on: handle)
            let channels = getInt64Property("\(prefix)/demux-channel-count", on: handle).map(Int.init)
            let isDefault = getBoolProperty("\(prefix)/default", on: handle) ?? false
            let isExternal = getBoolProperty("\(prefix)/external", on: handle) ?? false
            let extFile = getStringProperty("\(prefix)/external-filename", on: handle)
            let isSelected = getBoolProperty("\(prefix)/selected", on: handle) ?? false

            let localURL = extFile.flatMap { path -> URL? in
                path.hasPrefix("/") ? URL(fileURLWithPath: path) : nil
            }
            let displayTitle = title ?? lang ?? "轨道 #\(mpvID)"

            if typeStr == "audio" {
                let track = FramaPlayerTrack(
                    id: "a-\(mpvID)",
                    kind: .audio,
                    mpvTrackID: mpvID,
                    title: displayTitle,
                    language: lang,
                    codec: codec,
                    channels: channels,
                    isDefault: isDefault,
                    isExternal: isExternal
                )
                audios.append(track)
                if isSelected { selectedAudioTrackID = mpvID }
            } else if typeStr == "sub" {
                let track = FramaPlayerTrack(
                    id: "s-\(mpvID)",
                    kind: .subtitle,
                    mpvTrackID: mpvID,
                    title: displayTitle,
                    language: lang,
                    codec: codec,
                    isDefault: isDefault,
                    isExternal: isExternal,
                    isLocalFile: localURL != nil,
                    externalURL: localURL
                )
                subs.append(track)
                if isSelected { selectedSubtitleTrackID = mpvID }
            }
        }
        audioTracks = audios
        subtitleTracks = subs
        applyPendingRememberedTrackSelectionIfReady()
    }

    private func refreshChapters(on handle: OpaquePointer) {
        let count = Int(getInt64Property("chapter-list/count", on: handle) ?? 0)
        guard count > 0 else {
            chapters = []
            return
        }
        var parsed: [FramaChapterMarker] = []
        let capped = min(count, 128)
        parsed.reserveCapacity(capped)
        for idx in 0..<capped {
            let prefix = "chapter-list/\(idx)"
            let rawTitle = getStringProperty("\(prefix)/title", on: handle)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let display = rawTitle.isEmpty ? "章节 \(idx + 1)" : rawTitle
            let rawSec = getDoubleProperty("\(prefix)/time", on: handle) ?? 0
            let timeSec = (rawSec.isFinite && rawSec >= 0) ? rawSec : 0
            parsed.append(FramaChapterMarker(id: idx, title: display, timeSec: timeSec))
        }
        chapters = parsed
    }

    public func refreshRealtimeDiagnostics() {
        guard let handle = mpvHandle else { return }
        let hw = getStringProperty("hwdec-current", on: handle) ?? ""
        diagnostics.hardwareDecoder = (hw.isEmpty || hw == "no") ? "FFmpeg (LGPL) Software" : hw
        if let vCodec = getStringProperty("video-codec", on: handle), !vCodec.isEmpty {
            diagnostics.videoCodec = vCodec
        }
        if let aCodec = getStringProperty("audio-codec-name", on: handle), !aCodec.isEmpty {
            diagnostics.audioCodec = aCodec.uppercased()
        }
        if let pix = getStringProperty("video-params/pixelformat", on: handle), !pix.isEmpty {
            diagnostics.pixelFormat = pix
        }
        if let prim = getStringProperty("video-params/primaries", on: handle), !prim.isEmpty {
            diagnostics.colorPrimaries = prim
        }
        if let gamma = getStringProperty("video-params/gamma", on: handle), !gamma.isEmpty {
            diagnostics.transferGamma = gamma
        }
        if let w = getInt64Property("video-params/w", on: handle), w > 0 {
            diagnostics.videoWidth = Int(w)
        }
        if let h = getInt64Property("video-params/h", on: handle), h > 0 {
            diagnostics.videoHeight = Int(h)
        }
        if let cFps = getDoubleProperty("container-fps", on: handle), cFps > 0 {
            diagnostics.containerFPS = cFps
        }
        if let vFps = getDoubleProperty("estimated-vf-fps", on: handle), vFps > 0 {
            diagnostics.renderedFPS = vFps
        } else {
            diagnostics.renderedFPS = diagnostics.containerFPS
        }
        diagnostics.droppedFrames = getInt64Property("frame-drop-count", on: handle) ?? 0
        if let vBitrate = getDoubleProperty("video-bitrate", on: handle), vBitrate > 0 {
            diagnostics.videoBitrateMbps = vBitrate / 1_000_000.0
        }
        diagnostics.cacheDurationSec = max(0, getDoubleProperty("demuxer-cache-duration", on: handle) ?? 0)
        if let cacheBytes = getInt64Property("demuxer-cache-state/fw-bytes", on: handle), cacheBytes > 0 {
            diagnostics.cacheBytesMB = Double(cacheBytes) / (1024.0 * 1024.0)
        }
    }

    private func getStringProperty(_ name: String, on handle: OpaquePointer) -> String? {
        guard let cStr = mpv_get_property_string(handle, name) else { return nil }
        defer { mpv_free(cStr) }
        return String(cString: cStr)
    }

    private func getDoubleProperty(_ name: String, on handle: OpaquePointer) -> Double? {
        var out: Double = 0
        guard mpv_get_property(handle, name, MPV_FORMAT_DOUBLE, &out) >= 0 else { return nil }
        return out
    }

    private func getInt64Property(_ name: String, on handle: OpaquePointer) -> Int64? {
        var out: Int64 = 0
        guard mpv_get_property(handle, name, MPV_FORMAT_INT64, &out) >= 0 else { return nil }
        return out
    }

    private func getBoolProperty(_ name: String, on handle: OpaquePointer) -> Bool? {
        var out: Int32 = 0
        guard mpv_get_property(handle, name, MPV_FORMAT_FLAG, &out) >= 0 else { return nil }
        return out != 0
    }
    #elseif os(iOS)
    // MARK: - iOS / iPadOS Pure LGPL-2.1 FFmpeg + AVSampleBufferDisplayLayer Hardware Backend

    internal var iosDecodedVideoFrameCountForTesting: Int64 {
        iosFFmpegBackend?.decodedVideoFrameCountForTesting ?? 0
    }

    private func wireIOSFFmpegBackendCallbacks(_ backend: FFmpegSampleBufferBackend) {
        backend.onHandleDelta = { delta in
            Self.adjustLiveHandleCount(delta)
        }
        backend.onMetadataReady = { [weak self] meta in
            guard let self, !self.isShuttingDown else { return }
            self.durationSec = meta.durationSec
            self.audioTracks = meta.audioTracks
            self.iosEmbeddedSubtitleTracks = meta.subtitleTracks
            self.chapters = meta.chapters
            self.selectedAudioTrackID = meta.defaultAudioTrackID
            if (self.selectedSubtitleTrackID ?? 0) < 1000 && self.selectedSubtitleTrackID != 0 {
                self.selectedSubtitleTrackID = meta.defaultSubtitleTrackID
            } else {
                // External subtitle (>= 1000) or explicit Off (0) already selected before metadata arrived:
                // silence embedded subtitle decoder inside backend so it never wastes CPU (`[CD-08]`)!
                self.iosFFmpegBackend?.selectEmbeddedSubtitleTrack(nil)
            }
            self.diagnostics.videoCodec = meta.videoCodec
            self.diagnostics.audioCodec = meta.audioCodec
            self.diagnostics.hardwareDecoder = meta.hardwareDecoder
            self.diagnostics.pixelFormat = meta.pixelFormat
            self.diagnostics.colorPrimaries = meta.colorPrimaries
            self.diagnostics.transferGamma = meta.transferGamma
            self.diagnostics.videoWidth = meta.videoWidth
            self.diagnostics.videoHeight = meta.videoHeight
            self.diagnostics.containerFPS = meta.containerFPS
            self.diagnostics.renderedFPS = meta.containerFPS
            self.diagnostics.videoBitrateMbps = meta.videoBitrateMbps
            self.refreshTrackLists()
            self.applyPendingRememberedTrackSelectionIfReady()
        }
        backend.onHardwareDecoderChanged = { [weak self] updatedLabel in
            guard let self, !self.isShuttingDown else { return }
            self.diagnostics.hardwareDecoder = updatedLabel
        }
        backend.onStateChanged = { [weak self] newState in
            guard let self, !self.isShuttingDown else { return }
            self.state = newState
            self.sleepPreventer.update(for: newState)
        }
        backend.onProgressTick = { [weak self] sec, buffered, dropped in
            guard let self, !self.isShuttingDown else { return }
            self.currentTimeSec = sec
            self.bufferedTimeSec = max(sec, buffered)
            self.diagnostics.droppedFrames = dropped
            self.diagnostics.cacheDurationSec = max(0, self.bufferedTimeSec - sec)
            if let subID = self.selectedSubtitleTrackID, subID > 0, self.externalCueTable[subID] != nil {
                self.updateActiveExternalSubtitleCue(at: sec, forTrackID: subID)
            }
            let now = Date()
            if now.timeIntervalSince(self.lastFrequentUpdateAt) >= 0.4 {
                self.lastFrequentUpdateAt = now
                self.onFrequentTimeUpdate?(sec)
            }
            if now.timeIntervalSince(self.lastMilestoneReportAt) >= 12.0 {
                self.lastMilestoneReportAt = now
                self.onPositionMilestone?(sec, !self.state.isActivePlaying)
            }
        }
        backend.onEmbeddedTextSubtitleChanged = { [weak self] text in
            guard let self, !self.isShuttingDown else { return }
            guard let sid = self.selectedSubtitleTrackID, sid > 0, self.externalCueTable[sid] == nil else {
                return
            }
            self.currentSubtitleText = text
        }
        backend.onEmbeddedBitmapSubtitleChanged = { [weak self] bmp in
            guard let self, !self.isShuttingDown else { return }
            guard let sid = self.selectedSubtitleTrackID, sid > 0, self.externalCueTable[sid] == nil else {
                self.currentSubtitleBitmap = nil
                return
            }
            self.currentSubtitleBitmap = bmp
        }
        backend.onPlaybackEnded = { [weak self] in
            guard let self, !self.isShuttingDown else { return }
            self.state = .ended
            self.sleepPreventer.releaseAssertion()
            self.onPlaybackEnded?()
        }
        backend.onPiPControlRequest = { [weak self] action in
            guard let self, !self.isShuttingDown else { return }
            switch action {
            case .setPlaying(let shouldPlay):
                if shouldPlay {
                    self.play()
                } else {
                    self.pause()
                }
            case .skipBy(let delta):
                self.seekRelative(by: delta)
            }
        }
    }

    private func loadViaIOSFFmpeg(_ request: FramaMediaLoadRequest) {
        isShuttingDown = false
        iosLoadGeneration &+= 1
        let expectedLoadGen = iosLoadGeneration
        externalSubtitleLoadTask?.cancel()
        externalSubtitleLoadTask = nil
        iosEmbeddedSubtitleTracks.removeAll()
        avExternalTracks.removeAll()
        audioTracks = []
        subtitleTracks = []
        chapters = []
        selectedAudioTrackID = nil
        selectedSubtitleTrackID = nil
        currentSubtitleText = ""
        currentSubtitleBitmap = nil
        durationSec = 0

        if iosFFmpegBackend == nil {
            let backend = FFmpegSampleBufferBackend(
                displayLayer: sampleBufferDisplayLayer,
                isHeadless: isHeadless
            )
            iosFFmpegBackend = backend
            wireIOSFFmpegBackendCallbacks(backend)
        }
        iosFFmpegBackend?.setMuted(isMuted)
        iosFFmpegBackend?.setSpeed(playbackSpeed)
        iosFFmpegBackend?.load(request)

        // Asynchronously fetch and parse file:// and loopback http://127.0.0.1 external SRT/ASS tracks
        if !request.externalSubtitles.isEmpty {
            let extSpecs = request.externalSubtitles
            let allocatedTrackIDs = extSpecs.map { _ in allocateSyntheticSubtitleTrackID() }
            let subSession = self.loopbackSubtitleSession
            externalSubtitleLoadTask = Task { @MainActor [weak self] in
                var loadedTracks: [FramaPlayerTrack] = []
                var loadedCues: [Int: [(start: Double, end: Double, text: String)]] = [:]
                for (offset, spec) in extSpecs.enumerated() {
                    if Task.isCancelled { return }
                    let trackID = allocatedTrackIDs[offset]
                    let cues: [(start: Double, end: Double, text: String)]
                    if spec.url.isFileURL {
                        cues = Self.parseSubtitleCues(fromFile: spec.url)
                    } else if spec.url.host == "127.0.0.1",
                              let data = try? await Self.fetchBoundedSubtitleBytes(from: spec.url, session: subSession, maxBytes: 8 * 1024 * 1024),
                              let text = Self.decodeSubtitleText(from: data)
                    {
                        cues = Self.parseSubtitleCues(fromText: text)
                    } else {
                        cues = []
                    }
                    guard !Task.isCancelled,
                          let self,
                          !self.isShuttingDown,
                          self.iosLoadGeneration == expectedLoadGen
                    else {
                        return
                    }
                    guard !cues.isEmpty else { continue }
                    loadedCues[trackID] = cues
                    let formatGuess = spec.url.pathExtension.isEmpty ? "SRT" : spec.url.pathExtension.uppercased()
                    loadedTracks.append(
                        FramaPlayerTrack(
                            id: "ext-\(trackID)",
                            kind: .subtitle,
                            mpvTrackID: trackID,
                            title: spec.label,
                            language: spec.language,
                            codec: formatGuess,
                            isExternal: true,
                            isLocalFile: spec.url.isFileURL,
                            externalURL: spec.url.isFileURL ? spec.url : nil
                        )
                    )
                }
                guard !Task.isCancelled,
                      let self,
                      !self.isShuttingDown,
                      self.iosLoadGeneration == expectedLoadGen,
                      !loadedTracks.isEmpty
                else {
                    return
                }
                for (tid, cues) in loadedCues {
                    self.externalCueTable[tid] = cues
                }
                self.avExternalTracks.append(contentsOf: loadedTracks)
                self.refreshTrackLists()
                self.applyPendingRememberedTrackSelectionIfReady()
                if self.selectedSubtitleTrackID == nil, let firstExt = loadedTracks.first {
                    self.selectSubtitleTrack(firstExt.mpvTrackID, userInitiated: false)
                }
            }
        }
    }

    public func refreshTrackLists() {
        subtitleTracks = iosEmbeddedSubtitleTracks + avExternalTracks
        applyPendingRememberedTrackSelectionIfReady()
    }

    public func refreshRealtimeDiagnostics() {
        diagnostics.cacheDurationSec = max(0, bufferedTimeSec - currentTimeSec)
    }

    #else
    // MARK: - tvOS Stub AVFoundation Hardware Backend

    private func loadViaAVFoundation(_ request: FramaMediaLoadRequest) {
        isShuttingDown = false
        avLoadGeneration &+= 1
        let expectedLoadGen = avLoadGeneration
        externalSubtitleLoadTask?.cancel()
        externalSubtitleLoadTask = nil
        avStatusObservation?.invalidate()
        avTimeControlObservation?.invalidate()
        avAudibleOptionsByID.removeAll()
        avLegibleOptionsByID.removeAll()
        avExternalTracks.removeAll()
        audioTracks = []
        subtitleTracks = []
        chapters = []
        selectedAudioTrackID = nil
        selectedSubtitleTrackID = nil
        currentSubtitleText = ""
        durationSec = 0
        if let obs = avTimeObserver {
            pipCompanionPlayer.removeTimeObserver(obs)
            avTimeObserver = nil
        }
        if let endObs = avEndObserver {
            NotificationCenter.default.removeObserver(endObs)
            avEndObserver = nil
        }
        if let failObs = avFailedObserver {
            NotificationCenter.default.removeObserver(failObs)
            avFailedObserver = nil
        }

        let asset: AVURLAsset
        if !request.httpHeaders.isEmpty && !request.streamURL.isFileURL {
            asset = AVURLAsset(
                url: request.streamURL,
                options: ["AVURLAssetHTTPHeaderFieldsKey": request.httpHeaders]
            )
        } else {
            asset = AVURLAsset(url: request.streamURL)
        }
        let item = AVPlayerItem(asset: asset)
        item.audioTimePitchAlgorithm = .timeDomain
        pipCompanionPlayer.replaceCurrentItem(with: item)
        pipCompanionPlayer.isMuted = isMuted
        #if os(iOS)
        // Always maintain AVPlayer unity gain (1.0) on iOS so hardware AVAudioSession.outputVolume
        // is NEVER squared on launch (`0.25 * 0.25 = 6.25%`) nor jumps 4x on first swipe (`[A9-P0-02]`)!
        pipCompanionPlayer.volume = 1.0
        #else
        pipCompanionPlayer.volume = Float(volumePercent / 100.0)
        #endif
        applyAVFoundationEmbeddedLegibleStyle()
        diagnostics.hardwareDecoder = "AVFoundation VideoToolbox"

        avStatusObservation = item.observe(\.status, options: [.initial, .new]) { [weak self] observedItem, _ in
            Task { @MainActor [weak self] in
                guard let self, !self.isShuttingDown, self.pipCompanionPlayer.currentItem === observedItem else {
                    return
                }
                switch observedItem.status {
                case .unknown:
                    if self.isHeadless {
                        self.state = .playing
                    } else {
                        self.state = .loading
                    }
                case .readyToPlay:
                    let size = observedItem.presentationSize
                    if size.width > 0 && size.height > 0 {
                        self.diagnostics.videoWidth = Int(size.width.rounded())
                        self.diagnostics.videoHeight = Int(size.height.rounded())
                    }
                    let dur = observedItem.duration.seconds
                    if dur.isFinite && dur > 0 {
                        self.durationSec = dur
                    }
                    // Populate real iOS AVFoundation HDR transfer function & primaries (`[C8-P2-08]`)
                    for itemTrack in observedItem.tracks {
                        if let assetTrack = itemTrack.assetTrack, assetTrack.mediaType == .video,
                           let firstDesc = assetTrack.formatDescriptions.first
                        {
                            let fmtDesc = firstDesc as! CMFormatDescription
                            if let tf = CMFormatDescriptionGetExtension(
                                fmtDesc,
                                extensionKey: kCMFormatDescriptionExtension_TransferFunction
                            ) as? String {
                                self.diagnostics.transferGamma = tf
                            }
                            if let prim = CMFormatDescriptionGetExtension(
                                fmtDesc,
                                extensionKey: kCMFormatDescriptionExtension_ColorPrimaries
                            ) as? String {
                                self.diagnostics.colorPrimaries = prim
                            }
                            break
                        }
                    }
                    self.refreshTrackLists()
                    self.applyAVFoundationEmbeddedLegibleStyle()
                    Task { @MainActor [weak self] in
                        await self?.refreshAVFoundationChapters(for: observedItem.asset, expectedGen: expectedLoadGen)
                    }
                    if self.pipCompanionPlayer.rate > 0 {
                        self.state = .playing
                        self.sleepPreventer.update(for: .playing)
                    } else if self.state == .loading {
                        self.state = .paused
                        self.sleepPreventer.update(for: .paused)
                    }
                case .failed:
                    let rawErr = observedItem.error?.localizedDescription ?? "无法解码该媒体格式或网络连接已中断"
                    self.state = .failed(FramaRedactor.redactText("播放失败：\(rawErr)"))
                    self.sleepPreventer.releaseAssertion()
                @unknown default:
                    break
                }
            }
        }

        avTimeControlObservation = pipCompanionPlayer.observe(\.timeControlStatus, options: [.new]) { [weak self] player, _ in
            Task { @MainActor [weak self] in
                guard let self, !self.isShuttingDown else { return }
                if case .failed = self.state { return }
                if self.state == .ended { return }
                switch player.timeControlStatus {
                case .waitingToPlayAtSpecifiedRate:
                    if player.currentItem?.status == .readyToPlay {
                        self.state = .buffering
                    }
                case .playing:
                    self.state = .playing
                    self.sleepPreventer.update(for: .playing)
                case .paused:
                    if player.currentItem?.status == .readyToPlay && self.state != .ended {
                        self.state = .paused
                        self.sleepPreventer.update(for: .paused)
                    }
                @unknown default:
                    break
                }
            }
        }

        avEndObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self, !self.isShuttingDown else { return }
                self.state = .ended
                self.sleepPreventer.releaseAssertion()
                self.onPlaybackEnded?()
            }
        }

        avFailedObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] note in
            MainActor.assumeIsolated {
                guard let self, !self.isShuttingDown else { return }
                let err = (note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error)?.localizedDescription
                    ?? "网络传输中断"
                self.state = .failed(FramaRedactor.redactText("播放中断：\(err)"))
                self.sleepPreventer.releaseAssertion()
            }
        }

        if request.startPositionSec > 0.25 {
            let cm = CMTime(seconds: request.startPositionSec, preferredTimescale: 600)
            pipCompanionPlayer.seek(to: cm, toleranceBefore: .zero, toleranceAfter: .zero)
        }
        pipCompanionPlayer.playImmediately(atRate: Float(playbackSpeed))
        if isHeadless {
            state = .playing
        }

        // Asynchronously fetch and parse both file:// and loopback http://127.0.0.1 external SRT/ASS tracks
        if !request.externalSubtitles.isEmpty {
            let extSpecs = request.externalSubtitles
            let allocatedTrackIDs = extSpecs.map { _ in allocateSyntheticSubtitleTrackID() }
            let subSession = self.loopbackSubtitleSession
            externalSubtitleLoadTask = Task { @MainActor [weak self, weak item] in
                var loadedTracks: [FramaPlayerTrack] = []
                var loadedCues: [Int: [(start: Double, end: Double, text: String)]] = [:]
                for (offset, spec) in extSpecs.enumerated() {
                    if Task.isCancelled { return }
                    let trackID = allocatedTrackIDs[offset]
                    let cues: [(start: Double, end: Double, text: String)]
                    if spec.url.isFileURL {
                        cues = Self.parseSubtitleCues(fromFile: spec.url)
                    } else if spec.url.host == "127.0.0.1",
                              let data = try? await Self.fetchBoundedSubtitleBytes(from: spec.url, session: subSession, maxBytes: 8 * 1024 * 1024),
                              let text = Self.decodeSubtitleText(from: data)
                    {
                        cues = Self.parseSubtitleCues(fromText: text)
                    } else {
                        cues = []
                    }
                    guard !Task.isCancelled,
                          let self,
                          !self.isShuttingDown,
                          self.avLoadGeneration == expectedLoadGen,
                          let item,
                          self.pipCompanionPlayer.currentItem === item
                    else {
                        return
                    }
                    guard !cues.isEmpty else { continue }
                    loadedCues[trackID] = cues
                    let formatGuess = spec.url.pathExtension.isEmpty ? "SRT" : spec.url.pathExtension.uppercased()
                    loadedTracks.append(
                        FramaPlayerTrack(
                            id: "ext-\(trackID)",
                            kind: .subtitle,
                            mpvTrackID: trackID,
                            title: spec.label,
                            language: spec.language,
                            codec: formatGuess,
                            isExternal: true,
                            isLocalFile: spec.url.isFileURL,
                            externalURL: spec.url.isFileURL ? spec.url : nil
                        )
                    )
                }
                guard !Task.isCancelled,
                      let self,
                      !self.isShuttingDown,
                      self.avLoadGeneration == expectedLoadGen,
                      let item,
                      self.pipCompanionPlayer.currentItem === item,
                      !loadedTracks.isEmpty
                else {
                    return
                }
                for (tid, cues) in loadedCues {
                    self.externalCueTable[tid] = cues
                }
                self.avExternalTracks.append(contentsOf: loadedTracks)
                self.refreshTrackLists()
                self.applyPendingRememberedTrackSelectionIfReady()
                // Only auto-select first external subtitle when user/memory has NOT explicitly chosen or turned off (`0`)!
                if self.selectedSubtitleTrackID == nil, let firstExt = loadedTracks.first {
                    self.selectSubtitleTrack(firstExt.mpvTrackID, userInitiated: false)
                }
            }
        }

        let interval = CMTime(seconds: 0.2, preferredTimescale: 600)
        avTimeObserver = pipCompanionPlayer.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            MainActor.assumeIsolated {
                guard let self, !self.isShuttingDown else { return }
                let sec = max(0, time.seconds.isFinite ? time.seconds : 0)
                self.currentTimeSec = sec
                if let dur = self.pipCompanionPlayer.currentItem?.duration.seconds, dur.isFinite, dur > 0 {
                    self.durationSec = dur
                }
                if let range = self.pipCompanionPlayer.currentItem?.loadedTimeRanges.first?.timeRangeValue {
                    let end = CMTimeGetSeconds(range.start) + CMTimeGetSeconds(range.duration)
                    if end.isFinite {
                        self.bufferedTimeSec = max(sec, end)
                    }
                }
                if let subID = self.selectedSubtitleTrackID, subID > 0, self.externalCueTable[subID] != nil {
                    self.updateActiveExternalSubtitleCue(at: sec, forTrackID: subID)
                }
                let now = Date()
                if now.timeIntervalSince(self.lastFrequentUpdateAt) >= 0.4 {
                    self.lastFrequentUpdateAt = now
                    self.onFrequentTimeUpdate?(sec)
                }
                if now.timeIntervalSince(self.lastMilestoneReportAt) >= 12.0 {
                    self.lastMilestoneReportAt = now
                    self.refreshRealtimeDiagnostics()
                    self.onPositionMilestone?(sec, !self.state.isActivePlaying)
                }
            }
        }
    }

    public func refreshTrackLists() {
        guard let currentItem = pipCompanionPlayer.currentItem else {
            subtitleTracks = avExternalTracks
            return
        }
        avAudibleOptionsByID.removeAll()
        avLegibleOptionsByID.removeAll()
        var audios: [FramaPlayerTrack] = []
        var subs: [FramaPlayerTrack] = []

        if let audibleGroup = currentItem.asset.mediaSelectionGroup(forMediaCharacteristic: .audible) {
            let currentOption = currentItem.currentMediaSelection.selectedMediaOption(in: audibleGroup)
            for (idx, option) in audibleGroup.options.enumerated() {
                let id = idx + 1
                avAudibleOptionsByID[id] = (audibleGroup, option)
                let track = FramaPlayerTrack(
                    id: "av-a-\(id)",
                    kind: .audio,
                    mpvTrackID: id,
                    title: option.displayName,
                    language: option.extendedLanguageTag ?? option.locale?.identifier,
                    codec: "AVAudio",
                    isDefault: idx == 0
                )
                audios.append(track)
                if option == currentOption {
                    selectedAudioTrackID = id
                }
            }
            if selectedAudioTrackID == nil, let first = audios.first {
                selectedAudioTrackID = first.mpvTrackID
            }
        }

        if let legibleGroup = currentItem.asset.mediaSelectionGroup(forMediaCharacteristic: .legible) {
            let currentOption = currentItem.currentMediaSelection.selectedMediaOption(in: legibleGroup)
            for (idx, option) in legibleGroup.options.enumerated() {
                let id = idx + 1
                avLegibleOptionsByID[id] = (legibleGroup, option)
                let track = FramaPlayerTrack(
                    id: "av-s-\(id)",
                    kind: .subtitle,
                    mpvTrackID: id,
                    title: option.displayName,
                    language: option.extendedLanguageTag ?? option.locale?.identifier,
                    codec: "Embedded",
                    isDefault: idx == 0
                )
                subs.append(track)
                if option == currentOption && (selectedSubtitleTrackID ?? 0) < 1000 {
                    selectedSubtitleTrackID = id
                }
            }
        }

        subs.append(contentsOf: avExternalTracks)
        audioTracks = audios
        subtitleTracks = subs
        applyPendingRememberedTrackSelectionIfReady()
    }

    private func refreshAVFoundationChapters(for asset: AVAsset, expectedGen: UInt64) async {
        guard let locales = try? await asset.load(.availableChapterLocales),
              let preferredLocale = locales.first(where: { $0.identifier.lowercased().hasPrefix("zh") }) ?? locales.first,
              let groups = try? await asset.loadChapterMetadataGroups(
                  withTitleLocale: preferredLocale,
                  containingItemsWithCommonKeys: [.commonKeyTitle]
              ),
              !isShuttingDown,
              avLoadGeneration == expectedGen
        else {
            if avLoadGeneration == expectedGen {
                chapters = []
            }
            return
        }
        var parsed: [FramaChapterMarker] = []
        parsed.reserveCapacity(min(groups.count, 128))
        for (idx, group) in groups.prefix(128).enumerated() {
            let sec = group.timeRange.start.seconds
            let startSec = (sec.isFinite && sec >= 0) ? sec : 0
            var resolvedTitle = ""
            if let titleItem = AVMetadataItem.metadataItems(from: group.items, filteredByIdentifier: .commonIdentifierTitle).first {
                resolvedTitle = (try? await titleItem.load(.stringValue))?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            }
            let display = resolvedTitle.isEmpty ? "章节 \(idx + 1)" : resolvedTitle
            parsed.append(FramaChapterMarker(id: idx, title: display, timeSec: startSec))
        }
        guard !isShuttingDown, avLoadGeneration == expectedGen else { return }
        chapters = parsed
    }

    public func refreshRealtimeDiagnostics() {
        guard let item = pipCompanionPlayer.currentItem else { return }
        let size = item.presentationSize
        if size.width > 0 && size.height > 0 {
            diagnostics.videoWidth = Int(size.width.rounded())
            diagnostics.videoHeight = Int(size.height.rounded())
        }
        if let logEvent = item.accessLog()?.events.last {
            if logEvent.indicatedBitrate > 0 {
                diagnostics.videoBitrateMbps = logEvent.indicatedBitrate / 1_000_000.0
            }
            if logEvent.numberOfDroppedVideoFrames >= 0 {
                diagnostics.droppedFrames = Int64(logEvent.numberOfDroppedVideoFrames)
            }
        }
        diagnostics.cacheDurationSec = max(0, bufferedTimeSec - currentTimeSec)
    }
    #endif

    #if !os(macOS)
    private nonisolated static func fetchBoundedSubtitleBytes(
        from url: URL,
        session: URLSession,
        maxBytes: Int
    ) async throws -> Data {
        let (asyncBytes, resp) = try await session.bytes(from: url)
        if let http = resp as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            throw URLError(.badServerResponse)
        }
        if resp.expectedContentLength > Int64(maxBytes) {
            throw URLError(.dataLengthExceedsMaximum)
        }
        var buffer = Data()
        buffer.reserveCapacity(min(maxBytes, max(4096, Int(max(0, resp.expectedContentLength)))))
        for try await byte in asyncBytes {
            buffer.append(byte)
            if buffer.count > maxBytes {
                throw URLError(.dataLengthExceedsMaximum)
            }
        }
        return buffer
    }
    #endif
}
