import Foundation
import FramaCoreKit
import FramaPlayerKit
import SwiftUI
import UniformTypeIdentifiers

#if os(macOS)
import AppKit
#elseif canImport(UIKit)
import UIKit
#endif

// MARK: - Light-Transparent Cinema Player Container (66% Zero-Scrim Center + Dual-Shadow + Adaptive Floating Drawer)

public enum FramaSubtitleContentTypes {
    public static var allowed: [UTType] {
        var types: [UTType] = []
        for id in ["io.github.luissuarez.frama.sub-ass", "io.github.luissuarez.frama.sub-srt"] {
            if let declared = UTType(id) {
                types.append(declared)
            }
        }
        for ext in ["ass", "ssa", "srt", "vtt", "sub"] {
            if let byExt = UTType(filenameExtension: ext), !types.contains(byExt) {
                types.append(byExt)
            }
        }
        if !types.contains(.plainText) {
            types.append(.plainText)
        }
        return types
    }
}

public enum PlayerInspectorTab: String, CaseIterable, Identifiable, Sendable {
    case episodes = "选集"
    case tracks = "音轨字幕"
    case qualityAndDiagnostics = "播放设置"

    public var id: String { rawValue }
}

private enum GestureHUDKind {
    case brightness
    case volume
    case seekBackward
    case seekForward
    case speedHold

    var iconName: String {
        switch self {
        case .brightness: return "sun.max.fill"
        case .volume: return "speaker.wave.2.fill"
        case .seekBackward: return "gobackward.10"
        case .seekForward: return "goforward.10"
        case .speedHold: return "forward.fill"
        }
    }
}

public struct CinemaPlayerContainerView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    @ObservedObject private var engine: MpvMetalPlayerEngine
    @ObservedObject private var pipController: NativePictureInPictureController
    public let isMobileLandscapeStyle: Bool
    /// Explicit flag distinguishing iPhone portrait embedded 16:9 companion stage (`true`) from a standalone
    /// macOS `360x204` mini float-on-top window (`false`) (`[B8-P1-01, LOCK-MINI-FLOAT-VS-INLINE]`)!
    public let isEmbeddedInline16x9: Bool
    public let topSafeInset: CGFloat
    public let topBarLeadingInset: CGFloat
    public let topBarTrailingSafeInset: CGFloat
    public let leadingSafeInset: CGFloat
    public let stageHorizontalInset: CGFloat
    public let bottomSafeInset: CGFloat
    public let onToggleFullscreen: (() -> Void)?
    public let airPlayButtonBuilder: (() -> AnyView)?

    private enum ActiveGestureAxis {
        case horizontalSeek
        case verticalAdjust
    }

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @GestureState private var isBarScrubGestureLive = false
    @GestureState private var isSurfacePressOrDragLive = false
    @State private var inspectorTab: PlayerInspectorTab = .tracks
    @State private var isScrubbing = false
    @State private var scrubPreviewSec: Double = 0
    @State private var hoverPreviewFraction: Double?
    @State private var screenBrightness: Double = 0.78
    @State private var initialSystemBrightness: Double?
    @State private var didModifySystemBrightness = false
    @State private var activeGestureAxis: ActiveGestureAxis?
    @State private var dragSessionEvaluated = false
    @State private var dragStartedInSafeZone = false
    @State private var lastTemporaryHoldEndedAt: Date = .distantPast
    @State private var isPinchingActive = false
    @State private var dragStartBrightness: Double = 0.78
    @State private var dragStartVolume: Double = 80
    @State private var dragStartTimeSec: Double = 0
    @State private var gestureHUD: (kind: GestureHUDKind, text: String, progress: Double?)?
    @State private var gestureHUDDismissTask: Task<Void, Never>?
    @State private var doubleTapAccumulatedSec: Int = 0
    @State private var lastDoubleTapAt: Date = .distantPast
    @State private var shutterFlashOpacity: Double = 0
    @State private var isImportingLocalSubtitle = false
    @State private var hudAutoHideTask: Task<Void, Never>?
    @State private var lockBadgeVisible = true
    @State private var lockBadgeHideTask: Task<Void, Never>?
    @State private var pinchTriggeredInSession = false
    @State private var hold2xTriggerTask: Task<Void, Never>?
    @State private var lastHoverPoint: CGPoint?
    @State private var cleanModeHoverAnchor: CGPoint?
    @State private var isHoveringHUDControls = false
    @State private var isHoveringVolumeBar = false

    public init(
        coordinator: FramaAppCoordinator,
        isMobileLandscapeStyle: Bool = false,
        isEmbeddedInline16x9: Bool = false,
        avoidDynamicIslandLeadingInset: CGFloat = 0,
        topSafeInset: CGFloat? = nil,
        topBarLeadingInset: CGFloat? = nil,
        topBarTrailingSafeInset: CGFloat = 0,
        leadingSafeInset: CGFloat? = nil,
        stageHorizontalInset: CGFloat? = nil,
        bottomSafeInset: CGFloat? = nil,
        onToggleFullscreen: (() -> Void)? = nil,
        airPlayButtonBuilder: (() -> AnyView)? = nil
    ) {
        self.coordinator = coordinator
        self.engine = coordinator.playerEngine
        self.pipController = coordinator.pipController
        self.isMobileLandscapeStyle = isMobileLandscapeStyle
        self.isEmbeddedInline16x9 = isEmbeddedInline16x9
        self.topSafeInset = topSafeInset ?? (isMobileLandscapeStyle ? 12 : 8)
        let fallbackTopLead = max(20, avoidDynamicIslandLeadingInset)
        self.topBarLeadingInset = topBarLeadingInset ?? fallbackTopLead
        self.topBarTrailingSafeInset = topBarTrailingSafeInset
        let resolvedStageH = stageHorizontalInset ?? (isMobileLandscapeStyle ? max(24, avoidDynamicIslandLeadingInset) : 16)
        self.stageHorizontalInset = resolvedStageH
        self.leadingSafeInset = leadingSafeInset ?? resolvedStageH
        self.bottomSafeInset = bottomSafeInset ?? 18
        self.onToggleFullscreen = onToggleFullscreen
        self.airPlayButtonBuilder = airPlayButtonBuilder
    }

    private var effectiveDuration: Double {
        max(
            engine.durationSec,
            coordinator.nowPlayingEpisode?.durationSec ?? coordinator.nowPlayingItem?.durationSec ?? 1800
        )
    }

    private var displayedTimeSec: Double {
        isScrubbing ? scrubPreviewSec : engine.currentTimeSec
    }

    private var isVoiceOverActive: Bool {
        #if os(macOS)
        return NSWorkspace.shared.isVoiceOverEnabled
        #elseif canImport(UIKit)
        return UIAccessibility.isVoiceOverRunning
        #else
        return false
        #endif
    }

    private var floatingDrawerTrailingMargin: CGFloat {
        // Always keep an independent floating glass card with authentic air margins around Dynamic Island (`[A-P1-04]`)
        isMobileLandscapeStyle ? max(12, topBarTrailingSafeInset + 6) : max(16, topBarTrailingSafeInset + 12)
    }

    private func responsiveDrawerWidth(for viewportWidth: CGFloat) -> CGFloat {
        if isMobileLandscapeStyle {
            let maxSafeWidth = max(268, viewportWidth - floatingDrawerTrailingMargin - max(18, leadingSafeInset) - 220)
            return min(ObsidianMetrics.mobileFloatingDrawerWidth, min(maxSafeWidth, max(276, floor(viewportWidth * 0.34))))
        }
        return ObsidianMetrics.desktopInspectorWidth
    }

    private func activeInspectorReservedTrailing(for viewportWidth: CGFloat, viewportHeight: CGFloat = 900) -> CGFloat {
        guard coordinator.isPlayerInspectorVisible && !coordinator.isPlayerTouchLocked else {
            return stageHorizontalInset
        }
        // On desktop macOS, top-anchored Inspector (bottom = H - 178pt) never collides with the 132pt HUD Dock
        // across all legal standard player windows (`height >= 620pt`), keeping HUD & subtitles co-axially centered (`[R11-B-P1-4]`)!
        if !isMobileLandscapeStyle {
            if viewportHeight >= 620 || viewportWidth < 1120 {
                return stageHorizontalInset
            }
        }
        let drawerW = responsiveDrawerWidth(for: viewportWidth)
        return drawerW + floatingDrawerTrailingMargin + 14
    }

    private func activeInspectorSubtitleTrailing(for viewportWidth: CGFloat, viewportHeight: CGFloat = 900) -> CGFloat {
        guard coordinator.isPlayerInspectorVisible && !coordinator.isPlayerTouchLocked else {
            return stageHorizontalInset
        }
        if !isMobileLandscapeStyle && viewportHeight >= 620 {
            return stageHorizontalInset
        }
        let drawerW = responsiveDrawerWidth(for: viewportWidth)
        return drawerW + floatingDrawerTrailingMargin + 14
    }

    private static func formatPlaybackSpeed(_ speed: Double) -> String {
        let rounded = (speed * 100).rounded() / 100
        if abs(rounded - rounded.rounded()) < 0.005 {
            return String(format: "%.1f×", rounded)
        }
        if abs((rounded * 10) - (rounded * 10).rounded()) < 0.05 {
            return String(format: "%.1f×", rounded)
        }
        return String(format: "%.2f×", rounded)
    }

    private func resolvedVideoDisplayRect(in container: CGSize) -> CGRect {
        guard container.width > 1 && container.height > 1 else {
            return CGRect(origin: .zero, size: container)
        }
        let diag = engine.diagnostics
        let videoAspect: CGFloat = {
            if diag.videoWidth > 0 && diag.videoHeight > 0 {
                return CGFloat(diag.videoWidth) / CGFloat(diag.videoHeight)
            }
            return 16.0 / 9.0
        }()
        let containerAspect = container.width / container.height
        if engine.aspectMode == .fit {
            if videoAspect > containerAspect {
                let h = container.width / videoAspect
                return CGRect(x: 0, y: (container.height - h) * 0.5, width: container.width, height: h)
            } else {
                let w = container.height * videoAspect
                return CGRect(x: (container.width - w) * 0.5, y: 0, width: w, height: container.height)
            }
        }
        return CGRect(origin: .zero, size: container)
    }

    /// Only render SwiftUI text subtitles when `libmpv` is NOT rendering native ASS/SRT video frames
    /// (e.g. headless test probe, iOS external SRT/ASS cues, audio-only background drama mode, or
    /// macOS mini-window single-line primary-subtitle mode where native `sub-visibility` is suppressed `[B9-P1-01]`)
    /// — NEVER fabricate hardcoded static sentences on silent scenes!
    private func shouldRenderOverlaySubtitleText(forceMacMiniOverlay: Bool = false) -> Bool {
        guard engine.selectedSubtitleTrackID != 0,
              !engine.currentSubtitleText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        else {
            return false
        }
        #if os(macOS)
        return engine.isHeadless || engine.isAudioOnlyBackground || forceMacMiniOverlay
        #else
        return true
        #endif
    }

    private var isContextualSkipOrNextPillVisible: Bool {
        let introStart = coordinator.nowPlayingEpisode?.introStartSec ?? coordinator.nowPlayingItem?.introStartSec ?? 0
        let introEnd = coordinator.nowPlayingEpisode?.introEndSec ?? coordinator.nowPlayingItem?.introEndSec ?? 0
        let isWithinIntroWindow = introEnd > introStart && displayedTimeSec >= introStart && displayedTimeSec < introEnd
        if isWithinIntroWindow && (!coordinator.hasSkippedIntroForCurrentSession || coordinator.autoSkipUndoneForCurrentSession) {
            return true
        }
        if coordinator.autoNextCountdownRemainingSec != nil {
            return true
        }
        let creditsStart = coordinator.nowPlayingEpisode?.creditsStartSec ?? max(0, effectiveDuration - 90)
        let isNearCreditsWindow = effectiveDuration > 0 && (displayedTimeSec >= creditsStart || (effectiveDuration - displayedTimeSec) <= 90)
        if coordinator.nowPlayingItem?.kind == .series && isNearCreditsWindow && coordinator.canPlayNextEpisode {
            return true
        }
        return false
    }

    public var body: some View {
        GeometryReader { geo in
            let isCompactInline16x9 = isEmbeddedInline16x9
            let isMacMiniFloat = !isEmbeddedInline16x9 && !isMobileLandscapeStyle && (geo.size.width < 660 || geo.size.height < 380)
            #if os(macOS)
            // Keep `libmpv/libass` native subtitle rendering active at `480x270` in default bilingual mode
            // and only switch to SwiftUI compact overlay on ultra-narrow `< 240pt` height or explicit single-line mode (`[R11-B-P1-1]`)!
            let useMacMiniSingleLineOverlay = isMacMiniFloat
                && !engine.isSelectedSubtitleBitmapTrack
                && (geo.size.height < 240 || coordinator.compactStageMainSubtitleOnly)
            #else
            let useMacMiniSingleLineOverlay = false
            #endif
            let isShortLandscape = !isCompactInline16x9 && isMobileLandscapeStyle && geo.size.height < 460
            let inspectorReservedTrailing = activeInspectorReservedTrailing(for: geo.size.width, viewportHeight: geo.size.height)
            let inspectorSubtitleTrailing = activeInspectorSubtitleTrailing(for: geo.size.width, viewportHeight: geo.size.height)
            // Switch to slim left-stage transport whenever right drawer leaves < 620pt net width
            // (protects iPhone landscape AND mid-width iPad 890-940pt Split View `[A8-P2-05]`)!
            let hideChromeForMobileDrawer = coordinator.isPlayerInspectorVisible
                && (isShortLandscape || (isMobileLandscapeStyle && (geo.size.width - stageHorizontalInset - inspectorReservedTrailing) < 620))
            let leftStageInsetForDrawer: CGFloat = (leadingSafeInset <= 28) ? 24 : leadingSafeInset

            ZStack {
                // 1. Visual Stage: Pure black letterbox canvas + `.fit` placeholder ONLY when video frames are not live (`[A-06, MAC-P2-01]`)
                Group {
                    Color.black

                    let showPlaceholderStill = engine.isHeadless
                        || engine.isAudioOnlyBackground
                        || engine.state == .idle
                        || engine.state == .loading
                    if showPlaceholderStill, let item = coordinator.nowPlayingItem {
                        FramaArtworkView(
                            artworkSource: coordinator.nowPlayingEpisode?.stillArtwork ?? item.backdropArtwork ?? item.posterArtwork,
                            role: .backdrop,
                            authContext: coordinator.activeAuthContext,
                            expectedServerID: item.serverId,
                            fallbackTitle: item.title,
                            contentMode: .fit
                        )
                    }

                    if !engine.isHeadless {
                        FramaVideoSurfaceView(
                            engine: engine,
                            onPiPLayerReady: { avLayer in
                                coordinator.pipController.bind(playerLayer: avLayer)
                            },
                            onSampleBufferPiPReady: { sbLayer, delegate in
                                coordinator.pipController.bind(
                                    sampleBufferDisplayLayer: sbLayer,
                                    playbackDelegate: delegate
                                )
                                engine.attachPiPControllerForInvalidation(coordinator.pipController)
                            }
                        )
                    }
                }
                .frame(width: geo.size.width, height: geo.size.height)
                .clipped()

                // Graphical Bitmap Subtitle Layer (Blu-ray PGS / DVD VobSub / DVB mapped to real video display rect + HUD avoidance `[CD-P2-02]`)
                if engine.selectedSubtitleTrackID != 0,
                   !engine.isAudioOnlyBackground,
                   let bmpCue = engine.currentSubtitleBitmap
                {
                    let videoRect = resolvedVideoDisplayRect(in: geo.size)
                    let scale = CGFloat(min(1.5, max(0.7, engine.subtitleScale)))
                    let bmpW = min(videoRect.width * 0.96, videoRect.width * bmpCue.normalizedRect.width * scale)
                    let bmpH = min(videoRect.height * 0.45, videoRect.height * bmpCue.normalizedRect.height * scale)
                    let rawMidX = videoRect.minX + videoRect.width * bmpCue.normalizedRect.midX
                    let rawMidY = videoRect.minY + videoRect.height * bmpCue.normalizedRect.midY
                    let hudFloorY: CGFloat = coordinator.isPlayerPureCleanMode
                        ? (geo.size.height - max(12, bottomSafeInset) - bmpH * 0.5)
                        : (geo.size.height - (isCompactInline16x9 ? 74 : (isShortLandscape ? 116 : 158)) - bmpH * 0.5)
                    let clampedMidY = min(rawMidY, max(videoRect.minY + bmpH * 0.5, hudFloorY))
                    #if os(macOS)
                    Image(nsImage: NSImage(cgImage: bmpCue.cgImage, size: NSSize(width: bmpCue.cgImage.width, height: bmpCue.cgImage.height)))
                        .resizable()
                        .interpolation(.high)
                        .frame(width: bmpW, height: bmpH)
                        .position(x: rawMidX, y: clampedMidY)
                        .allowsHitTesting(false)
                    #else
                    Image(uiImage: UIImage(cgImage: bmpCue.cgImage))
                        .resizable()
                        .interpolation(.high)
                        .frame(width: bmpW, height: bmpH)
                        .position(x: rawMidX, y: clampedMidY)
                        .allowsHitTesting(false)
                    #endif
                }

                // True OLED Power-Saving Dark Stage Curtain when Audio-Only Background Drama Mode is enabled (`[A-P2-5]`)
                if engine.isAudioOnlyBackground {
                    Color.black.opacity(0.92)
                        .ignoresSafeArea()
                        .allowsHitTesting(false)
                }

                // Touch / Click, Scroll-Wheel & Context-Menu Surface (`accessibilityHidden` so VoiceOver never traps on clear pane!)
                gestureSurface(in: geo.size, isCompactInline16x9: isCompactInline16x9)
                    .accessibilityHidden(true)

                // Subtle Camera Shutter Flash on ⌘S / Screenshot (`[B9-P2-01]`, skipped under Reduce Motion)
                if shutterFlashOpacity > 0.005 {
                    Color.white.opacity(shutterFlashOpacity)
                        .ignoresSafeArea()
                        .allowsHitTesting(false)
                }

                if coordinator.isPlayerPureCleanMode && isVoiceOverActive {
                    Button("显示播放控制栏") {
                        coordinator.isPlayerPureCleanMode = false
                    }
                    .buttonStyle(.plain)
                    .frame(width: 44, height: 44)
                    .opacity(0.01)
                    .accessibilityLabel("显示播放控制栏")
                }

                // 2. Buffering / Loading Indicator, Audio-Only Background Drama Pill & Playback Error Recovery Overlay
                playbackStatusOverlay

                if engine.isAudioOnlyBackground {
                    Button {
                        coordinator.setAudioOnlyBackgroundDramaMode(false)
                    } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "headphones")
                                .font(.system(size: 14, weight: .bold))
                                .foregroundStyle(ObsidianPalette.accentGold)
                            Text("后台省电听剧中 · 轻点恢复画面")
                                .obsidianFont(size: 13.5, weight: .bold, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                        }
                        .padding(.horizontal, 18)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(
                            Capsule()
                                .fill(.ultraThinMaterial)
                                .overlay(Capsule().fill(Color.black.opacity(0.72)))
                        )
                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.9))
                        .shadow(color: Color.black.opacity(0.5), radius: 14, x: 0, y: 6)
                    }
                    .obsidianGlassButton()
                }

                // 2c. Active System PiP Placeholder Card (Replaces blank black stage while video floats in system PiP `[A8-P1-02]`)
                if pipController.isActive && !isMacMiniFloat {
                    VStack(spacing: 12) {
                        Image(systemName: "pip.fill")
                            .font(.system(size: isCompactInline16x9 ? 22 : 30, weight: .medium))
                            .foregroundStyle(ObsidianPalette.accentGold)
                        Text("正在系统画中画中播放")
                            .obsidianFont(size: isCompactInline16x9 ? 13 : 15, weight: .bold, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Button {
                            coordinator.restorePlayerFromPictureInPicture()
                        } label: {
                            Label("恢复至应用内观看", systemImage: "arrow.down.right.and.arrow.up.left")
                                .obsidianFont(size: isCompactInline16x9 ? 12 : 13, weight: .semibold, maxScale: 1.15)
                                .foregroundStyle(ObsidianPalette.ctaText)
                                .padding(.horizontal, 16)
                                .frame(minHeight: 38)
                                .background(ObsidianPalette.ctaFill, in: Capsule())
                                .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianPrimaryCTAButton()
                    }
                    .padding(.horizontal, 22)
                    .padding(.vertical, 16)
                    .background(
                        RoundedRectangle(cornerRadius: 16, style: .continuous)
                            .fill(ObsidianPalette.bgElevated.opacity(0.90))
                            .overlay(
                                RoundedRectangle(cornerRadius: 16, style: .continuous)
                                    .strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8)
                            )
                    )
                    .shadow(color: Color.black.opacity(0.45), radius: 18, x: 0, y: 6)
                }

                // 3. Bilingual Hierarchical Dual-Shadow Subtitle Overlay (Generous breathing gap in mini float, 16:9 companion & iPad portrait `[A-P1-03, A-P1-05, A9-P1-02, B9-P1-01]`)
                if shouldRenderOverlaySubtitleText(forceMacMiniOverlay: useMacMiniSingleLineOverlay) && !isScrubbing && !pipController.isActive {
                    VStack {
                        Spacer()
                        // Only force single-line mini collapse below 240pt height so 480x270 respects `compactStageMainSubtitleOnly` (`[B-P2-02]`)
                        let isCompactMiniHeight = isMacMiniFloat && geo.size.height < 240
                        let compactSkipActive = isCompactInline16x9 && !coordinator.isPlayerPureCleanMode && isContextualSkipOrNextPillVisible
                        let isTallPortraitStage = !isCompactInline16x9 && isMobileLandscapeStyle && geo.size.height > geo.size.width * 1.15
                        let videoRect = resolvedVideoDisplayRect(in: geo.size)
                        let baseFontSize: CGFloat = isCompactInline16x9
                            ? 11.8
                            : (isMacMiniFloat ? (isCompactMiniHeight ? 10.5 : 11.2) : (hideChromeForMobileDrawer ? 13.0 : (isShortLandscape ? 15.0 : 18.0)))
                        let leadingSubInset: CGFloat = isCompactInline16x9
                            ? 16
                            : (isMacMiniFloat ? (isCompactMiniHeight ? 18 : 28) : (hideChromeForMobileDrawer ? leftStageInsetForDrawer : stageHorizontalInset))
                        let trailingSubInset: CGFloat = isCompactInline16x9
                            ? 16
                            : (isMacMiniFloat ? (isCompactMiniHeight ? 18 : 28) : (hideChromeForMobileDrawer ? (inspectorReservedTrailing + 10) : inspectorSubtitleTrailing))
                        // Generous clearance across all stages:
                        // - iPhone 16:9 Companion uses single-row bottom scrub bar (`54pt` normal, `84pt` above skip pill `[R12-A-P1-02]`)
                        // - macOS Mini Float lifts subtitles cleanly to `54pt` (360x204) / `62pt` (480x270) (`[R12-B-P1-03]`)
                        // - Mobile Landscape Drawer dynamically scales with `engine.subtitleScale` (`[R12-A-P3-02]`)
                        let drawerDynamicBottomClearance = max(
                            94,
                            bottomSafeInset + 68 + max(0, CGFloat(engine.subtitleScale - 1.0) * 28)
                        )
                        let standardBottomClearance: CGFloat = isCompactInline16x9
                            ? (coordinator.isPlayerPureCleanMode ? 10 : (compactSkipActive ? 84 : 52))
                            : (isMacMiniFloat
                                ? (coordinator.isPlayerPureCleanMode ? 10 : (isCompactMiniHeight ? 54 : 62))
                                : (hideChromeForMobileDrawer
                                    ? drawerDynamicBottomClearance
                                    : (coordinator.isPlayerPureCleanMode ? max(22, bottomSafeInset + 6) : (isShortLandscape ? 124 : 168))))
                        let tallPortraitClearance: CGFloat = max(
                            standardBottomClearance,
                            max(0, (geo.size.height - videoRect.maxY) - 64)
                        )
                        let bottomClearance = isTallPortraitStage ? tallPortraitClearance : standardBottomClearance
                        // During brief HUD visibility inside the 226pt iPhone 16:9 companion box, hide secondary bilingual line
                        // so 4 vertical bands never crowd; full bilingual subtitles return automatically in Pure-Clean mode (`[R13-A-P2-02, R13-B-P1-03]`)!
                        bilingualSubtitleBlock(
                            baseFontSize: baseFontSize * CGFloat(engine.subtitleScale),
                            preferSinglePrimaryLine: isCompactInline16x9 || isMacMiniFloat,
                            compactMiniStagePill: isCompactInline16x9 || isMacMiniFloat,
                            hideSecondaryLine: isCompactMiniHeight
                                || compactSkipActive
                                || (isCompactInline16x9 && !coordinator.isPlayerPureCleanMode)
                                || ((isCompactInline16x9 || isMacMiniFloat) && coordinator.compactStageMainSubtitleOnly)
                        )
                        .padding(.leading, leadingSubInset)
                        .padding(.trailing, trailingSubInset)
                        .frame(maxWidth: .infinity)
                        .padding(.bottom, bottomClearance)
                        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: coordinator.isPlayerPureCleanMode)
                    }
                    .allowsHitTesting(false)
                }

                // 3b. Slim Single-Row Left-Stage Mini Transport while iPhone/iPad Drawer is open
                // (Intentionally omits top-left `< 返回` so users NEVER accidentally kill playback while trying to close the drawer `[A-P1-07]`!)
                if hideChromeForMobileDrawer && !coordinator.isPlayerTouchLocked {
                    VStack {
                        Spacer()
                        HStack(spacing: 4) {
                            Button {
                                engine.seekRelative(by: -10)
                            } label: {
                                Image(systemName: "gobackward.10")
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                    .contentShape(Rectangle())
                            }
                            .obsidianGlassButton()
                            .accessibilityLabel("快退 10 秒")

                            Button {
                                engine.togglePlayPause()
                                if !engine.state.isActivePlaying {
                                    coordinator.nowPlaying.notifyManualPause()
                                }
                            } label: {
                                Image(systemName: engine.state.isActivePlaying ? "pause.fill" : "play.fill")
                                    .font(.system(size: 13, weight: .bold))
                                    .offset(x: engine.state.isActivePlaying ? 0 : 1.0)
                                    .foregroundStyle(ObsidianPalette.ctaText)
                                    .frame(width: 28, height: 28)
                                    .background(ObsidianPalette.ctaFill, in: Circle())
                                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                    .contentShape(Rectangle())
                            }
                            .obsidianPrimaryCTAButton()
                            .accessibilityLabel(engine.state.isActivePlaying ? "暂停" : "播放")

                            Button {
                                engine.seekRelative(by: 10)
                            } label: {
                                Image(systemName: "goforward.10")
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                    .contentShape(Rectangle())
                            }
                            .obsidianGlassButton()
                            .accessibilityLabel("快进 10 秒")

                            accessibleScrubBar(trackHeight: 3.5, knobSize: 10, hitPaddingTop: 12, hitPaddingBottom: 12)
                                .frame(height: 28)

                            Text("-\(Self.formatTimecode(max(0, effectiveDuration - displayedTimeSec)))")
                                .font(.system(size: 10.5, weight: .semibold))
                                .monospacedDigit()
                                .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.92))
                                .fixedSize(horizontal: true, vertical: false)
                                .padding(.trailing, 8)
                        }
                        .padding(.leading, 4)
                        .frame(maxWidth: min(440, max(240, geo.size.width - leftStageInsetForDrawer - inspectorReservedTrailing - 12)))
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 22, tintOpacity: 0.54)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 22, style: .continuous)
                                .strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8)
                        )
                        .shadow(color: Color.black.opacity(0.36), radius: 10, x: 0, y: 4)
                        .frame(maxWidth: .infinity)
                        .padding(.leading, leftStageInsetForDrawer)
                        .padding(.trailing, inspectorReservedTrailing + 4)
                        // Clear iPhone landscape Home Indicator 21pt gesture zone (`[A-09]`)
                        .padding(.bottom, max(22, bottomSafeInset + 4))
                    }
                    .transition(.opacity)
                }

                // 4. Temporary 2.0x Hold Pill, Contextual Gesture HUD or Shortcut Feedback Pill
                // Avoids 4-layer occlusion inside 226pt 16:9 companion stage and avoids repeating the episode title already visible in top bar (`[A-P1-06]`)!
                let topChromeVisibleNow = !coordinator.isPlayerPureCleanMode
                    && !hideChromeForMobileDrawer
                    && !coordinator.isPlayerTouchLocked
                let suppressRedundantEpisodeBanner: Bool = {
                    guard !engine.isTemporaryHold2x, gestureHUD == nil, let hud = coordinator.transientPlayerHUD else {
                        return false
                    }
                    guard hud.text.hasPrefix("正在连播") else { return false }
                    // In 16:9 companion, the episode title sits immediately below the video; on iPad/landscape with top bar open, it's already in the header!
                    if isCompactInline16x9 { return true }
                    if topChromeVisibleNow && isMobileLandscapeStyle { return true }
                    return false
                }()
                if !suppressRedundantEpisodeBanner && (engine.isTemporaryHold2x || gestureHUD != nil || coordinator.transientPlayerHUD != nil) {
                    let isHold2x = engine.isTemporaryHold2x
                    let activeIcon: String = isHold2x
                        ? GestureHUDKind.speedHold.iconName
                        : (gestureHUD?.kind.iconName ?? coordinator.transientPlayerHUD?.systemImage ?? "sparkles")
                    let activeText: String = isHold2x
                        ? "2.0× 倍速快播中"
                        : (gestureHUD?.text ?? coordinator.transientPlayerHUD?.text ?? "")
                    let barProgress: Double? = isHold2x ? nil : gestureHUD?.progress
                    let hudTopClearance: CGFloat = topChromeVisibleNow
                        ? ((isCompactInline16x9 || isMacMiniFloat) ? 38 : max(68, topSafeInset + 56))
                        : ((isCompactInline16x9 || isMacMiniFloat) ? 8 : max(20, topSafeInset + 10))
                    VStack {
                        HStack(spacing: isMacMiniFloat ? 6 : 8) {
                            Image(systemName: activeIcon)
                                .font(.system(size: isMacMiniFloat ? 11 : 12.5, weight: .bold))
                                .foregroundStyle(isHold2x ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                            Text(activeText)
                                .font(.system(size: isMacMiniFloat ? 11.5 : 13, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .lineLimit(1)
                                .monospacedDigit()
                            if let barProgress {
                                ZStack(alignment: .leading) {
                                    Capsule().fill(Color.white.opacity(0.22)).frame(width: isMacMiniFloat ? 48 : 68, height: 4)
                                    Capsule().fill(Color.white).frame(width: max(4, (isMacMiniFloat ? 48 : 68) * CGFloat(min(1, max(0, barProgress)))), height: 4)
                                }
                            }
                        }
                        .padding(.horizontal, isMacMiniFloat ? 11 : 15)
                        .padding(.vertical, isMacMiniFloat ? 5.5 : 8)
                        .background(
                            Capsule()
                                .fill(.ultraThinMaterial)
                                .overlay(Capsule().fill(Color(red: 14 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(0.78)))
                        )
                        .overlay(
                            Capsule().strokeBorder(
                                isHold2x ? ObsidianPalette.accentGold.opacity(0.72) : ObsidianPalette.borderGlassHighlight,
                                lineWidth: isHold2x ? 0.95 : 0.8
                            )
                        )
                        .padding(.top, hudTopClearance)
                        Spacer()
                    }
                    .transition(reduceMotion ? .opacity : .opacity.combined(with: .scale(scale: 0.96)))
                    .allowsHitTesting(false)
                }

                // 5. Persistent macOS Window Drag Strip (remains draggable even in 360x204 / 480x270 mini float & pure-clean mode!)
                #if os(macOS)
                if !isMobileLandscapeStyle && !isCompactInline16x9 {
                    VStack {
                        PlayerWindowTopDragStrip()
                            .frame(height: isMacMiniFloat ? 30 : 36)
                        Spacer()
                    }
                }
                #endif

                // 6. Accidental Touch Lock Button (Always reachable for VoiceOver / Keyboard even after 2.6s auto-hide!)
                if coordinator.isPlayerTouchLocked {
                    if lockBadgeVisible || isVoiceOverActive {
                        // Keep Unlock capsule on the top-right corner matching the top-right Lock trigger (`[R12-A-P2-04]`)!
                        VStack {
                            HStack {
                                Spacer()
                                Button {
                                    lockBadgeHideTask?.cancel()
                                    coordinator.isPlayerTouchLocked = false
                                    scheduleHUDAutoHide()
                                } label: {
                                    Label("屏幕已锁定 · 轻点解锁", systemImage: "lock.fill")
                                        .obsidianFont(size: 13, weight: .semibold, maxScale: 1.15)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .padding(.horizontal, 14)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(
                                            Capsule()
                                                .fill(.ultraThinMaterial)
                                                .overlay(Capsule().fill(Color.black.opacity(0.54)))
                                        )
                                        .overlay(Capsule().strokeBorder(Color.white.opacity(0.26), lineWidth: 0.9))
                                }
                                .obsidianGlassButton()
                                .padding(.trailing, max(16, topBarTrailingSafeInset + 16))
                            }
                            Spacer()
                        }
                        .padding(.top, max(14, topSafeInset))
                        .transition(.opacity)
                    } else {
                        // Hidden keyboard/accessibility unlock fallback so keyboard/assistive users are NEVER trapped!
                        VStack {
                            HStack {
                                Spacer()
                                Button("解锁播放画面") {
                                    lockBadgeHideTask?.cancel()
                                    coordinator.isPlayerTouchLocked = false
                                    scheduleHUDAutoHide()
                                }
                                .buttonStyle(.plain)
                                .frame(width: 44, height: 44)
                                .opacity(0.01)
                                .accessibilityLabel("屏幕已锁定，点击解锁播放画面")
                                .padding(.trailing, max(16, topBarTrailingSafeInset + 16))
                            }
                            Spacer()
                        }
                        .padding(.top, max(14, topSafeInset))
                    }
                } else if !coordinator.isPlayerPureCleanMode && !hideChromeForMobileDrawer {
                    if isCompactInline16x9 {
                        compactInline16x9Controls
                    } else if isMacMiniFloat {
                        // ALL macOS mini floating windows (`< 660x380`, covering both `480x270` and `360x204`)
                        // adapt control count to width so scrub bar retains >= 170pt & >= 62% clear center (`[MAC-P1-05]`)!
                        macUltraCompactMiniFloatControls(viewportWidth: geo.size.width)
                    } else {
                        // 7. Light-Transparent Edge Scrims: Center strictly >= 62% zero-mask clear across ALL viewports!
                        VStack(spacing: 0) {
                            let topBarTrailingInset: CGFloat = isMobileLandscapeStyle
                                ? inspectorReservedTrailing
                                : max(floatingDrawerTrailingMargin, topBarTrailingSafeInset + 16)
                            ZStack(alignment: .top) {
                                CinemaTopEdgeScrim(isCompactLandscape: isShortLandscape)
                                    .frame(height: isShortLandscape ? 88 : 96)
                                topControlBar(isShortLandscape: isShortLandscape, isMiniFloatWindow: false)
                                    .padding(.leading, topBarLeadingInset)
                                    .padding(.trailing, topBarTrailingInset)
                                    .padding(.top, isShortLandscape ? max(10, topSafeInset) : topSafeInset)
                                    .onHover { hovering in
                                        isHoveringHUDControls = hovering
                                        if hovering { hudAutoHideTask?.cancel() } else { scheduleHUDAutoHide() }
                                    }
                            }

                            Spacer(minLength: 0)

                            ZStack(alignment: .bottom) {
                                CinemaBottomEdgeScrim()
                                    .frame(height: isShortLandscape ? 102 : 132)
                                if isMobileLandscapeStyle {
                                    mobileLandscapeBottomControls
                                        .padding(.leading, stageHorizontalInset)
                                        .padding(.trailing, inspectorReservedTrailing)
                                        .padding(.bottom, max(isShortLandscape ? 10 : 14, bottomSafeInset))
                                } else {
                                    let availableDockW = max(320, geo.size.width - stageHorizontalInset - inspectorReservedTrailing)
                                    desktopFloatingHUDDock(availableDockWidth: availableDockW)
                                        .padding(.leading, stageHorizontalInset)
                                        .padding(.trailing, inspectorReservedTrailing)
                                        .padding(.bottom, bottomSafeInset)
                                        .onHover { hovering in
                                            isHoveringHUDControls = hovering
                                            if hovering { hudAutoHideTask?.cancel() } else { scheduleHUDAutoHide() }
                                        }
                                }
                            }
                        }
                        .transition(.opacity)
                    }
                } else if coordinator.isPlayerPureCleanMode && !isCompactInline16x9 && !isMacMiniFloat && !hideChromeForMobileDrawer {
                    // Contextual Skip-Intro / Next-Episode floats unobtrusively even during Pure-Clean immersive playback!
                    VStack {
                        Spacer()
                        contextualSkipAndNextRow()
                            .padding(.horizontal, stageHorizontalInset)
                            .padding(.bottom, max(18, bottomSafeInset + 6))
                    }
                    .transition(.opacity)
                }

                // 8. Right-Side Compact Rounded Liquid-Glass Floating Card
                // Top-anchored cleanly below top-right trigger buttons on macOS (`y = 58..594pt` at 900pt) so lower stage & subtitles stay 100% co-axial (`[B8-P1-01]`)!
                if coordinator.isPlayerInspectorVisible && !coordinator.isPlayerTouchLocked && !isCompactInline16x9 && !isMacMiniFloat {
                    HStack {
                        Spacer()
                        if isMobileLandscapeStyle {
                            floatingInspectorDrawer
                                .frame(width: responsiveDrawerWidth(for: geo.size.width))
                                .frame(
                                    maxHeight: isShortLandscape
                                        ? max(220, geo.size.height - 20)
                                        : min(556, max(200, geo.size.height - 176))
                                )
                                .padding(.vertical, isShortLandscape ? 10 : 12)
                                .padding(.trailing, floatingDrawerTrailingMargin)
                        } else {
                            VStack(spacing: 0) {
                                floatingInspectorDrawer
                                    .frame(width: responsiveDrawerWidth(for: geo.size.width))
                                    .frame(maxHeight: min(536, max(220, geo.size.height - 236)))
                                Spacer(minLength: 0)
                            }
                            .padding(.top, topSafeInset + 54)
                            .padding(.trailing, floatingDrawerTrailingMargin)
                        }
                    }
                    .transition(reduceMotion ? .opacity : .move(edge: .trailing).combined(with: .opacity))
                }
            }
            #if os(macOS)
            .onAppear {
                coordinator.isCompactMacPlayerWindow = isMacMiniFloat
                engine.setSuppressNativeTextSubtitles(useMacMiniSingleLineOverlay)
                let activeClearance: Double = isMacMiniFloat
                    ? (coordinator.isPlayerPureCleanMode ? 10 : (geo.size.height < 240 ? 54 : 62))
                    : (coordinator.isPlayerPureCleanMode ? 28 : 168)
                engine.updateSubtitleViewportMetrics(heightPt: Double(geo.size.height), bottomClearancePt: activeClearance)
                if isMacMiniFloat && coordinator.isPlayerInspectorVisible {
                    coordinator.isPlayerInspectorVisible = false
                }
            }
            .onChange(of: useMacMiniSingleLineOverlay) { _, suppress in
                engine.setSuppressNativeTextSubtitles(suppress)
            }
            .onChange(of: isMacMiniFloat) { _, mini in
                coordinator.isCompactMacPlayerWindow = mini
                // Dismiss ghost inspector immediately when entering compact mini-float size (`[R11-B-P1-3, R12-B-P1-04]`)!
                if mini && coordinator.isPlayerInspectorVisible {
                    coordinator.isPlayerInspectorVisible = false
                }
            }
            .onChange(of: geo.size.height) { _, nextH in
                let activeClearance: Double = isMacMiniFloat
                    ? (coordinator.isPlayerPureCleanMode ? 10 : (nextH < 240 ? 54 : 62))
                    : (coordinator.isPlayerPureCleanMode ? 28 : 168)
                engine.updateSubtitleViewportMetrics(heightPt: Double(nextH), bottomClearancePt: activeClearance)
            }
            .onChange(of: coordinator.isPlayerPureCleanMode) { _, clean in
                let activeClearance: Double = isMacMiniFloat
                    ? (clean ? 10 : (geo.size.height < 240 ? 54 : 62))
                    : (clean ? 28 : 168)
                engine.updateSubtitleViewportMetrics(heightPt: Double(geo.size.height), bottomClearancePt: activeClearance)
            }
            .onContinuousHover { phase in
                switch phase {
                case .active(let pt):
                    lastHoverPoint = pt
                    if coordinator.isPlayerPureCleanMode {
                        if let anchor = cleanModeHoverAnchor {
                            let dx = pt.x - anchor.x
                            let dy = pt.y - anchor.y
                            guard hypot(dx, dy) > 14 else { return }
                        }
                        cleanModeHoverAnchor = nil
                        withAnimation(reduceMotion ? nil : .easeOut(duration: 0.18)) {
                            coordinator.isPlayerPureCleanMode = false
                        }
                    }
                    scheduleHUDAutoHide()
                case .ended:
                    scheduleHUDAutoHide()
                }
            }
            #endif
        }
        .fileImporter(
            isPresented: $isImportingLocalSubtitle,
            allowedContentTypes: FramaSubtitleContentTypes.allowed,
            allowsMultipleSelection: false
        ) { result in
            if case .success(let urls) = result, let url = urls.first {
                coordinator.mountScopedLocalSubtitle(fileURL: url)
            }
        }
        .onAppear {
            #if canImport(UIKit) && !os(tvOS)
            let sysBright = Double(UIScreen.main.brightness)
            screenBrightness = sysBright
            if initialSystemBrightness == nil {
                initialSystemBrightness = sysBright
            }
            didModifySystemBrightness = false
            #if os(iOS)
            // Pre-attach in-bounds MPVolumeView on player appear to suppress iOS system volume HUD from frame 0 (`[UX-02]`)!
            SystemVolumeBridge.shared.attachToActiveWindowIfNeeded()
            #endif
            #endif
            if coordinator.nowPlayingItem?.kind == .series {
                inspectorTab = .episodes
            } else {
                inspectorTab = .tracks
            }
            coordinator.activePlayerInspectorTab = inspectorTab
            engine.setControlsOverlayVisible(!coordinator.isPlayerPureCleanMode)
            scheduleHUDAutoHide()
        }
        .onChange(of: inspectorTab) { _, nextTab in
            coordinator.activePlayerInspectorTab = nextTab
        }
        .onChange(of: isEmbeddedInline16x9) { _, isInline in
            if isInline {
                scheduleHUDAutoHide()
            }
        }
        .onDisappear {
            // Respect user's darkened night brightness when leaving the player instead of flashing back bright (`[A7-P2-1]`)!
            hudAutoHideTask?.cancel()
            hudAutoHideTask = nil
            lockBadgeHideTask?.cancel()
            lockBadgeHideTask = nil
            hold2xTriggerTask?.cancel()
            hold2xTriggerTask = nil
            gestureHUDDismissTask?.cancel()
            gestureHUDDismissTask = nil
            isScrubbing = false
            activeGestureAxis = nil
            engine.setSuppressNativeTextSubtitles(false)
            if engine.isTemporaryHold2x {
                engine.endTemporarySpeedHold()
            }
        }
        // Cancellation-safe GestureState cleanup (`[C9-P1-01]`, `[C9-P1-03]`):
        // guarantees `isScrubbing` and `isTemporaryHold2x` ALWAYS reset if iOS/macOS cancels a gesture!
        .onChange(of: isBarScrubGestureLive) { _, live in
            if !live && !isSurfacePressOrDragLive && isScrubbing {
                isScrubbing = false
                scheduleHUDAutoHide()
            }
        }
        .onChange(of: isSurfacePressOrDragLive) { _, live in
            if !live {
                hold2xTriggerTask?.cancel()
                hold2xTriggerTask = nil
                if engine.isTemporaryHold2x {
                    lastTemporaryHoldEndedAt = Date()
                    engine.endTemporarySpeedHold()
                }
                if !isBarScrubGestureLive && isScrubbing {
                    isScrubbing = false
                }
                activeGestureAxis = nil
                dragSessionEvaluated = false
                dragStartedInSafeZone = false
                scheduleHUDAutoHide()
            }
        }
        .onChange(of: coordinator.screenshotFlashCounter) { _, _ in
            guard !reduceMotion else { return }
            shutterFlashOpacity = 0.34
            withAnimation(.easeOut(duration: 0.22)) {
                shutterFlashOpacity = 0
            }
        }
        #if os(macOS)
        .onReceive(NSWorkspace.shared.publisher(for: \.isVoiceOverEnabled)) { enabled in
            if enabled {
                hudAutoHideTask?.cancel()
                hudAutoHideTask = nil
                lockBadgeHideTask?.cancel()
                lockBadgeHideTask = nil
                lockBadgeVisible = true
                coordinator.isPlayerPureCleanMode = false
            } else {
                scheduleHUDAutoHide()
            }
        }
        #elseif canImport(UIKit)
        .onReceive(NotificationCenter.default.publisher(for: UIAccessibility.voiceOverStatusDidChangeNotification)) { _ in
            if UIAccessibility.isVoiceOverRunning {
                hudAutoHideTask?.cancel()
                hudAutoHideTask = nil
                lockBadgeHideTask?.cancel()
                lockBadgeHideTask = nil
                lockBadgeVisible = true
                coordinator.isPlayerPureCleanMode = false
            } else {
                if coordinator.isPlayerTouchLocked {
                    scheduleLockBadgeAutoHide()
                }
                scheduleHUDAutoHide()
            }
        }
        #endif
        .onChange(of: coordinator.isPlayerTouchLocked) { _, locked in
            lockBadgeHideTask?.cancel()
            if locked {
                lockBadgeVisible = true
                scheduleLockBadgeAutoHide()
            } else {
                lockBadgeVisible = true
            }
        }
        .onChange(of: coordinator.isPlayerPureCleanMode) { _, pureClean in
            engine.setControlsOverlayVisible(!pureClean)
            #if os(macOS)
            if pureClean {
                cleanModeHoverAnchor = lastHoverPoint
                if let win = NSApp.keyWindow, win.styleMask.contains(.fullScreen) {
                    NSCursor.setHiddenUntilMouseMoves(true)
                }
            } else {
                cleanModeHoverAnchor = nil
            }
            #endif
            if !pureClean {
                scheduleHUDAutoHide()
            }
        }
        .onChange(of: isImportingLocalSubtitle) { _, open in
            coordinator.isLocalFilePickerPresented = open
        }
        .onChange(of: coordinator.isPlayerInspectorVisible) { _, inspectorOpen in
            if isMobileLandscapeStyle {
                engine.setControlsOverlayVisible(!inspectorOpen && !coordinator.isPlayerPureCleanMode)
            } else {
                // Keep libmpv horizontal margins symmetric & full-width (`[R11-B-P1-4]`)
                engine.setInspectorDrawerInset(0)
            }
            if !inspectorOpen {
                scheduleHUDAutoHide()
            }
        }
        .onChange(of: engine.state) { _, _ in
            scheduleHUDAutoHide()
        }
    }

    @ViewBuilder
    private func bilingualSubtitleBlock(
        baseFontSize: CGFloat,
        preferSinglePrimaryLine: Bool = false,
        compactMiniStagePill: Bool = false,
        hideSecondaryLine: Bool = false
    ) -> some View {
        let lines = engine.currentSubtitleText
            .components(separatedBy: .newlines)
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
        let useBackdropPill = coordinator.isSubtitleBackdropBoxEnabled
        VStack(spacing: compactMiniStagePill ? 2.5 : (preferSinglePrimaryLine ? 2.5 : 3.5)) {
            if let primary = lines.first {
                CinemaOutlinedSubtitleText(
                    text: primary,
                    fontSize: baseFontSize,
                    weight: .semibold,
                    foreground: Color.white,
                    lineLimit: preferSinglePrimaryLine ? 1 : 2,
                    minimumScaleFactor: preferSinglePrimaryLine ? 0.86 : 0.92,
                    outlineEnabled: !useBackdropPill,
                    compact: compactMiniStagePill
                )
            }
            if lines.count > 1 && !hideSecondaryLine {
                let secondary = lines.dropFirst().joined(separator: " ")
                let subSize = compactMiniStagePill ? max(10.5, baseFontSize * 0.84) : max(11.5, baseFontSize * 0.78)
                CinemaOutlinedSubtitleText(
                    text: secondary,
                    fontSize: subSize,
                    weight: useBackdropPill ? .medium : .semibold,
                    foreground: useBackdropPill ? Color(red: 0xEC / 255.0, green: 0xF1 / 255.0, blue: 0xFA / 255.0) : Color.white.opacity(0.96),
                    lineLimit: compactMiniStagePill ? 1 : 2,
                    minimumScaleFactor: compactMiniStagePill ? 0.84 : 0.90,
                    outlineEnabled: !useBackdropPill,
                    compact: compactMiniStagePill
                )
            }
        }
        .padding(.horizontal, useBackdropPill ? (compactMiniStagePill ? 10 : 16) : 4)
        .padding(.vertical, useBackdropPill ? (compactMiniStagePill ? 3.5 : 5.5) : 0)
        .background(
            Group {
                if useBackdropPill {
                    // Pure dark obsidian ink veil (NO `.ultraThinMaterial` grey washout over bright snow `[B8-P1-02]`):
                    // tone-matched to the dark HUD Dock while delivering >= 6.8:1 contrast on whiteout highlights!
                    RoundedRectangle(cornerRadius: compactMiniStagePill ? 8 : 10, style: .continuous)
                        .fill(Color(red: 8 / 255.0, green: 9 / 255.0, blue: 14 / 255.0).opacity(compactMiniStagePill ? 0.56 : 0.52))
                        .overlay(
                            RoundedRectangle(cornerRadius: compactMiniStagePill ? 8 : 10, style: .continuous)
                                .strokeBorder(Color.white.opacity(0.08), lineWidth: 0.5)
                        )
                }
            }
        )
    }

    private func scheduleLockBadgeAutoHide() {
        lockBadgeHideTask?.cancel()
        guard !isVoiceOverActive else {
            lockBadgeVisible = true
            return
        }
        lockBadgeHideTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 2_600_000_000)
            guard !Task.isCancelled, !isVoiceOverActive, coordinator.isPlayerTouchLocked else { return }
            withAnimation(reduceMotion ? nil : .easeOut(duration: 0.25)) {
                lockBadgeVisible = false
            }
        }
    }

    private func scheduleHUDAutoHide() {
        hudAutoHideTask?.cancel()
        hudAutoHideTask = nil
        guard !isVoiceOverActive,
              !isHoveringHUDControls,
              engine.state.isActivePlaying,
              !coordinator.isPlayerInspectorVisible,
              !isScrubbing,
              !coordinator.isPlayerPureCleanMode
        else {
            return
        }
        hudAutoHideTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 3_500_000_000)
            guard !Task.isCancelled,
                  !isVoiceOverActive,
                  !isHoveringHUDControls,
                  engine.state.isActivePlaying,
                  !coordinator.isPlayerInspectorVisible,
                  !isScrubbing
            else { return }
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.28)) {
                coordinator.isPlayerPureCleanMode = true
            }
        }
    }

    private func openInspector(on tab: PlayerInspectorTab) {
        if coordinator.isPlayerInspectorVisible && inspectorTab == tab {
            if reduceMotion {
                coordinator.isPlayerInspectorVisible = false
            } else {
                withAnimation(.spring(response: 0.26, dampingFraction: 0.86)) {
                    coordinator.isPlayerInspectorVisible = false
                }
            }
            scheduleHUDAutoHide()
            return
        }
        inspectorTab = tab
        if reduceMotion {
            coordinator.isPlayerInspectorVisible = true
        } else {
            withAnimation(.spring(response: 0.28, dampingFraction: 0.85)) {
                coordinator.isPlayerInspectorVisible = true
            }
        }
        hudAutoHideTask?.cancel()
    }

    // MARK: - Buffering & Failure State Layer

    @ViewBuilder
    private var playbackStatusOverlay: some View {
        switch engine.state {
        case .loading, .buffering:
            ProgressView()
                .controlSize(.large)
                .tint(.white)
                .padding(18)
                .background(.ultraThinMaterial, in: Circle())
                .allowsHitTesting(false)
                .accessibilityLabel("正在缓冲")
        case .failed(let message):
            VStack(spacing: 12) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(.system(size: 26, weight: .semibold))
                    .foregroundStyle(ObsidianPalette.dangerRose)
                Text("无法播放当前片源")
                    .obsidianFont(size: 15.5, weight: .bold, relativeTo: .headline, maxScale: 1.5)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                Text(message)
                    .obsidianFont(size: 12.5, relativeTo: .footnote, maxScale: 1.5)
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .multilineTextAlignment(.center)
                    .lineLimit(6)
                    .frame(maxWidth: 380)
                HStack(spacing: 10) {
                    if coordinator.requiresReauthenticationServerID != nil && !coordinator.isKidsModeActive {
                        Button {
                            Task {
                                await coordinator.stopAndClosePlayer()
                                coordinator.openReauthenticationSheet()
                            }
                        } label: {
                            Text("重新验证账号")
                                .obsidianFont(size: 13, weight: .bold, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.ctaText)
                                .padding(.horizontal, 16)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.ctaFill, in: Capsule())
                        }
                        .obsidianPrimaryCTAButton()
                    } else {
                        Button {
                            Task { await coordinator.retryCurrentPlayback() }
                        } label: {
                            Text("重试播放")
                                .obsidianFont(size: 13, weight: .bold, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.ctaText)
                                .padding(.horizontal, 16)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.ctaFill, in: Capsule())
                        }
                        .obsidianPrimaryCTAButton()
                    }

                    if coordinator.nowPlayingItem?.isLiveCoreItem == true && !coordinator.isKidsModeActive {
                        Button {
                            coordinator.openRouteManagement()
                        } label: {
                            Text("切换线路")
                                .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 16)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.bgSurface, in: Capsule())
                        }
                        .obsidianGlassButton()
                    }
                }
            }
            .padding(20)
            .background(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .fill(.ultraThinMaterial)
                    .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(ObsidianPalette.bgElevated.opacity(0.86)))
            )
            .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
        default:
            EmptyView()
        }
    }

    // MARK: - Dedicated macOS Mini Float-on-Top Chrome (`360x204` .. `480x270`, `[B8-P1-01]`, `[B9-P1-03]`, `[A9-P1-01]`)
    // Preserves traffic-light safe zone (`68pt`), single-row transport with -10s/+10s, pin & restore, and 64.7%..73.3% clear center!

    private func macUltraCompactMiniFloatControls(viewportWidth: CGFloat) -> some View {
        let isNarrowMini = viewportWidth < 420
        // Compact macOS mini-window chrome aligned cleanly with y=14..16pt traffic lights & preserving >= 66.7% clear center (`[B7-P1-02]`)!
        let topBtnSize: CGFloat = isNarrowMini ? 22 : 24
        let topHitSize: CGFloat = 28
        return VStack(spacing: 0) {
            ZStack(alignment: .top) {
                LinearGradient(
                    colors: [Color.black.opacity(0.42), Color.clear],
                    startPoint: .top,
                    endPoint: .bottom
                )
                .frame(height: 40)
                .allowsHitTesting(false)
                HStack(spacing: 5) {
                    // On 480x270 provide quick `<` back button; on 360x204 ultra-narrow mini float rely on native red close,
                    // restore-window, and `Esc` so the movie title gets an extra 34pt of clean readability (`[B7-P1-02]`)!
                    if !isNarrowMini {
                        Button {
                            Task { await coordinator.stopAndClosePlayer() }
                        } label: {
                            Image(systemName: "chevron.left")
                                .font(.system(size: 10.5, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: topBtnSize, height: topBtnSize)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.34)
                                        .clipShape(Circle())
                                )
                                .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.75))
                                .higTouchTarget(minWidth: topHitSize, minHeight: topHitSize)
                        }
                        .obsidianGlassButton()
                        .help("退出播放并返回片库 (Esc)")
                        .accessibilityLabel("退出播放并返回片库")
                    }

                    Text(coordinator.nowPlayingItem?.title ?? "正在播放")
                        .font(.system(size: 11.5, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .lineLimit(1)
                        .truncationMode(.tail)
                        .cinemaDualTextShadow(compact: true)
                        .layoutPriority(-1)

                    Spacer(minLength: 4)

                    Button {
                        coordinator.toggleFloatOnTopWithHUD()
                    } label: {
                        Image(systemName: coordinator.isFloatOnTopEnabled ? "pin.fill" : "pin")
                            .font(.system(size: 10.5, weight: .semibold))
                            .foregroundStyle(coordinator.isFloatOnTopEnabled ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                            .frame(width: topBtnSize, height: topBtnSize)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: coordinator.isFloatOnTopEnabled ? 0.42 : 0.32)
                                    .clipShape(Circle())
                            )
                            .overlay(
                                Circle().strokeBorder(
                                    coordinator.isFloatOnTopEnabled ? ObsidianPalette.accentGold.opacity(0.75) : ObsidianPalette.borderGlassHighlight,
                                    lineWidth: 0.85
                                )
                            )
                            .higTouchTarget(minWidth: topHitSize, minHeight: topHitSize)
                    }
                    .obsidianGlassButton()
                    .help(coordinator.isFloatOnTopEnabled ? "取消窗口置顶 (⌘⇧T)" : "保持窗口置顶 (⌘⇧T)")
                    .accessibilityLabel(coordinator.isFloatOnTopEnabled ? "取消窗口置顶" : "保持窗口置顶")

                    Button {
                        coordinator.requestRestoreStandardMacPlayerWindow()
                    } label: {
                        Image(systemName: "macwindow")
                            .font(.system(size: 10.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: topBtnSize, height: topBtnSize)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.32)
                                    .clipShape(Circle())
                            )
                            .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.75))
                            .higTouchTarget(minWidth: topHitSize, minHeight: topHitSize)
                    }
                    .obsidianGlassButton()
                    .help("还原标准播放大窗 (⌘⇧M)")
                    .accessibilityLabel("还原标准播放窗口")
                }
                .padding(.leading, topBarLeadingInset <= 28 ? 10 : max(76, topBarLeadingInset))
                .padding(.trailing, 8)
                .padding(.top, 2)
            }
            .onHover { h in
                isHoveringHUDControls = h
                if h { hudAutoHideTask?.cancel() } else { scheduleHUDAutoHide() }
            }

            Spacer(minLength: 0)

            ZStack(alignment: .bottom) {
                LinearGradient(
                    colors: [Color.clear, Color.black.opacity(0.44)],
                    startPoint: .top,
                    endPoint: .bottom
                )
                .frame(height: 52)
                .allowsHitTesting(false)
                HStack(spacing: isNarrowMini ? 6 : 5) {
                    Button {
                        engine.setMuted(!engine.isMuted)
                    } label: {
                        Image(systemName: engine.isMuted || engine.volumePercent < 1 ? "speaker.slash.fill" : "speaker.wave.2.fill")
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: 24, height: 24)
                    }
                    .obsidianGlassButton()
                    .accessibilityLabel(engine.isMuted ? "取消静音" : "静音")

                    if !isNarrowMini {
                        Button {
                            engine.seekRelative(by: -10)
                        } label: {
                            Image(systemName: "gobackward.10")
                                .font(.system(size: 11.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 24, height: 24)
                        }
                        .obsidianGlassButton()
                        .accessibilityLabel("快退 10 秒")
                    }

                    Button {
                        engine.togglePlayPause()
                        if !engine.state.isActivePlaying {
                            coordinator.nowPlaying.notifyManualPause()
                        }
                    } label: {
                        Image(systemName: engine.state.isActivePlaying ? "pause.fill" : "play.fill")
                            .font(.system(size: 11, weight: .bold))
                            .offset(x: engine.state.isActivePlaying ? 0 : 0.8)
                            .foregroundStyle(ObsidianPalette.ctaText)
                            .frame(width: 24, height: 24)
                            .background(ObsidianPalette.ctaFill, in: Circle())
                            .higTouchTarget(minWidth: 28, minHeight: 28)
                    }
                    .obsidianPrimaryCTAButton()
                    .accessibilityLabel(engine.state.isActivePlaying ? "暂停" : "播放")

                    if !isNarrowMini {
                        Button {
                            engine.seekRelative(by: 10)
                        } label: {
                            Image(systemName: "goforward.10")
                                .font(.system(size: 11.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 24, height: 24)
                        }
                        .obsidianGlassButton()
                        .accessibilityLabel("快进 10 秒")
                    }

                    accessibleScrubBar(trackHeight: 3.5, knobSize: 10, hitPaddingTop: 8, hitPaddingBottom: 8)
                        .frame(minWidth: isNarrowMini ? 96 : 120, maxWidth: .infinity)
                        .frame(height: 20)

                    let remainingSec = max(0, effectiveDuration - displayedTimeSec)
                    Text("-\(Self.formatTimecode(remainingSec))")
                        .font(.system(size: 10.5, weight: .semibold))
                        .monospacedDigit()
                        .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.95))
                        .fixedSize(horizontal: true, vertical: false)
                        .help("\(Self.formatTimecode(displayedTimeSec)) / \(Self.formatTimecode(effectiveDuration))")

                    if let onToggleFullscreen {
                        Button {
                            coordinator.prepareEnterFullscreenFromMiniWindow()
                            onToggleFullscreen()
                        } label: {
                            Image(systemName: "arrow.up.left.and.arrow.down.right")
                                .font(.system(size: 11, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 24, height: 24)
                        }
                        .obsidianGlassButton()
                        .help("进入全屏播放 (F)")
                        .accessibilityLabel("全屏播放")
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .background(
                    ZStack {
                        LiquidGlassCapsuleBackground(cornerRadius: 11, tintOpacity: 0.34)
                        RoundedRectangle(cornerRadius: 11, style: .continuous)
                            .fill(
                                LinearGradient(
                                    colors: [Color.white.opacity(0.14), Color.clear],
                                    startPoint: .top,
                                    endPoint: .center
                                )
                            )
                    }
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 11, style: .continuous)
                        .strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.75)
                )
                .padding(.horizontal, 8)
                .padding(.bottom, 5)
            }
            .onHover { h in
                isHoveringHUDControls = h
                if h { hudAutoHideTask?.cancel() } else { scheduleHUDAutoHide() }
            }
        }
    }

    // MARK: - Dedicated iPhone Portrait 16:9 Inline Mini-Stage Controls (>= 63.7% Clear Center & ZERO Hit-Box Overlap!)

    private var compactInline16x9Controls: some View {
        VStack(spacing: 0) {
            ZStack(alignment: .top) {
                CinemaTopEdgeScrim().frame(height: 32)
                HStack(spacing: 0) {
                    Button {
                        coordinator.minimizeOrClosePlayer()
                    } label: {
                        HStack(spacing: 4) {
                            Image(systemName: "chevron.left")
                                .font(.system(size: 11.5, weight: .bold))
                            Text(pipController.isActive ? "收起" : "返回")
                                .font(.system(size: 11.5, weight: .semibold))
                        }
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 10)
                        .frame(height: 30)
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.52)
                                .clipShape(Capsule())
                        )
                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                        .frame(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget, alignment: .leading)
                        .contentShape(Rectangle())
                    }
                    .obsidianGlassButton()
                    .accessibilityLabel(pipController.isActive ? "收起至后台画中画播放" : "退出播放并返回")

                    Spacer()

                    if let airPlayButtonBuilder {
                        let routeActive = coordinator.isExternalAudioRouteActive
                        // Standard Apple `airplayaudio` glyph for local audio output routing (HomePod / AirPods / Bluetooth `[R11-A-P2-03]`)!
                        ZStack {
                            Image(systemName: "airplayaudio")
                                .font(.system(size: 13.5, weight: .semibold))
                                .foregroundStyle(routeActive ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                                .frame(width: 30, height: 30)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.42)
                                        .clipShape(Circle())
                                )
                                .overlay(
                                    Circle()
                                        .strokeBorder(
                                            routeActive ? ObsidianPalette.accentGold.opacity(0.85) : ObsidianPalette.borderGlassHighlight,
                                            lineWidth: routeActive ? 1.05 : 0.7
                                        )
                                )
                                .allowsHitTesting(false)
                            airPlayButtonBuilder()
                                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                        }
                        .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                        .contentShape(Rectangle())
                    }

                    let canMiniPiP = pipController.isSupportedAndReady || pipController.isActive || engine.canEnterSystemPiPOnDemand
                    if canMiniPiP {
                        Button {
                            coordinator.togglePictureInPicture()
                        } label: {
                            Image(systemName: pipController.isActive ? "pip.exit" : "pip.enter")
                                .font(.system(size: 12.5, weight: .semibold))
                                .foregroundStyle(pipController.isActive ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                                .frame(width: 30, height: 30)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                        .clipShape(Circle())
                                )
                                .overlay(
                                    Circle().strokeBorder(
                                        pipController.isActive ? ObsidianPalette.accentGold.opacity(0.85) : ObsidianPalette.borderGlassHighlight,
                                        lineWidth: pipController.isActive ? 1.05 : 0.7
                                    )
                                )
                                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                .contentShape(Rectangle())
                        }
                        .obsidianGlassButton()
                        .accessibilityLabel(pipController.isActive ? "退出画中画" : "画中画")
                    }

                    Menu {
                        ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                            Button("\(Self.formatPlaybackSpeed(spd)) 倍速") {
                                engine.setSpeed(spd)
                            }
                        }
                    } label: {
                        Text(Self.formatPlaybackSpeed(engine.playbackSpeed))
                            .font(.system(size: 11, weight: .bold))
                            .monospacedDigit()
                            .foregroundStyle(engine.playbackSpeed == 1.0 ? ObsidianPalette.textPrimary : ObsidianPalette.accentGold)
                            .padding(.horizontal, 9)
                            .frame(height: 30)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.42)
                                    .clipShape(Capsule())
                            )
                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                            .frame(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget, alignment: .trailing)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("播放倍速")
                }
                .padding(.horizontal, 12)
                .padding(.top, 4)
            }

            // Center 3-Button Transport Cluster (Apple TV+ / Infuse / YouTube Paradigm `[R12-A-P1-02, R13-B-P1-03]`):
            // Placed cleanly in upper-middle band so subtitles sit comfortably above the single-row bottom scrub bar!
            Spacer().frame(height: 8)

            HStack(spacing: 26) {
                Button {
                    engine.seekRelative(by: -10)
                } label: {
                    Image(systemName: "gobackward.10")
                        .font(.system(size: 17, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(width: 38, height: 38)
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.44)
                                .clipShape(Circle())
                        )
                        .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.75))
                        .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                        .contentShape(Rectangle())
                }
                .obsidianGlassButton()
                .accessibilityLabel("快退 10 秒")

                Button {
                    engine.togglePlayPause()
                    if !engine.state.isActivePlaying {
                        coordinator.nowPlaying.notifyManualPause()
                    }
                } label: {
                    Image(systemName: engine.state.isActivePlaying ? "pause.fill" : "play.fill")
                        .font(.system(size: 18, weight: .bold))
                        .offset(x: engine.state.isActivePlaying ? 0 : 1.5)
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .frame(width: 44, height: 44)
                        .background(ObsidianPalette.ctaFill, in: Circle())
                        .shadow(color: Color.black.opacity(0.40), radius: 10, x: 0, y: 4)
                        .contentShape(Circle())
                }
                .obsidianPrimaryCTAButton()
                .accessibilityLabel(engine.state.isActivePlaying ? "暂停" : "播放")

                Button {
                    engine.seekRelative(by: 10)
                } label: {
                    Image(systemName: "goforward.10")
                        .font(.system(size: 17, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(width: 38, height: 38)
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.44)
                                .clipShape(Circle())
                        )
                        .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.75))
                        .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                        .contentShape(Rectangle())
                }
                .obsidianGlassButton()
                .accessibilityLabel("快进 10 秒")
            }

            Spacer(minLength: 0)

            // Compact 28pt Skip Intro / Next Episode pill in 16:9 Portrait Mode (yields cleanly while scrubbing `[UX-09]`)!
            contextualSkipAndNextRow(compactInline: true)
                .padding(.horizontal, 12)
                .padding(.bottom, 2)
                .opacity(isScrubbing ? 0 : 1)
                .allowsHitTesting(!isScrubbing)

            ZStack(alignment: .bottom) {
                CinemaBottomEdgeScrim().frame(height: 46)
                // Clean Single-Row Bottom Bar: dedicated full-width 44pt scrub touch zone with ZERO adjacent button collisions (`[R12-A-P1-02]`)!
                HStack(spacing: 8) {
                    timecodeMicroPill(
                        "\(Self.formatTimecode(displayedTimeSec)) / \(Self.formatTimecode(effectiveDuration))",
                        fontSize: 10.5
                    )

                    accessibleScrubBar(trackHeight: 4, knobSize: 12, hitPaddingTop: 14, hitPaddingBottom: 14)
                        .frame(height: ObsidianMetrics.minTouchTarget)

                    if let onToggleFullscreen {
                        Button(action: onToggleFullscreen) {
                            Image(systemName: "arrow.up.left.and.arrow.down.right")
                                .font(.system(size: 12, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 30, height: 30)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.48)
                                        .clipShape(Circle())
                                )
                                .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                .contentShape(Rectangle())
                        }
                        .obsidianGlassButton()
                        .accessibilityLabel("横屏全屏播放")
                    }
                }
                .padding(.leading, 14)
                .padding(.trailing, 8)
                .padding(.bottom, 2)
            }
        }
    }

    // MARK: - Top Control Bar (Single-Line Guaranteed, Real PiP & AirPlay, Full Tooltips)

    private func topIconWellSurface<Content: View>(
        isActive: Bool = false,
        @ViewBuilder content: () -> Content
    ) -> some View {
        content()
            .frame(width: 36, height: 36)
            .background(
                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: isActive ? 0.48 : 0.34)
                    .clipShape(Circle())
            )
            .overlay(
                Circle().strokeBorder(
                    isActive ? ObsidianPalette.accentGold.opacity(0.85) : Color.white.opacity(0.24),
                    lineWidth: isActive ? 1.15 : 0.85
                )
            )
            .contentShape(Circle())
            #if !os(macOS)
            .higTouchTarget()
            #endif
    }

    private func topControlBar(isShortLandscape: Bool, isMiniFloatWindow: Bool = false) -> some View {
        HStack(spacing: isMiniFloatWindow ? 6 : 10) {
            // On iPhone Landscape fullscreen, tapping the top-left button gracefully returns to the 16:9 Portrait
            // Companion player instead of terminating the playback session (`[R11-A-P1-02]`)!
            let isPhoneLandscapeFullscreen = isShortLandscape && onToggleFullscreen != nil
            Button {
                if isPhoneLandscapeFullscreen {
                    onToggleFullscreen?()
                } else {
                    coordinator.minimizeOrClosePlayer()
                }
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: isPhoneLandscapeFullscreen ? "chevron.down" : "chevron.left")
                        .font(.system(size: 13.5, weight: .bold))
                    if !isMiniFloatWindow {
                        Text(isPhoneLandscapeFullscreen ? "退出全屏" : (pipController.isActive ? "收起" : "返回"))
                            .font(.system(size: 13.5, weight: .semibold))
                            .lineLimit(1)
                    }
                }
                .foregroundStyle(ObsidianPalette.textPrimary)
                .padding(.horizontal, isMiniFloatWindow ? 10 : 13)
                .frame(minHeight: isMiniFloatWindow ? 32 : 36)
                .background(
                    Capsule()
                        .fill(.ultraThinMaterial)
                        .overlay(Capsule().fill(Color.black.opacity(0.48)))
                )
                .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                .higTouchTarget(minWidth: isMiniFloatWindow ? 44 : 68, minHeight: ObsidianMetrics.minTouchTarget)
            }
            .obsidianGlassButton()
            .fixedSize(horizontal: true, vertical: false)
            .help(isPhoneLandscapeFullscreen ? "退出全屏返回竖屏伴随播放" : "退出播放并返回片库 (Esc)")
            .accessibilityLabel(isPhoneLandscapeFullscreen ? "退出全屏返回竖屏播放" : "退出播放并返回片库")

            // Apple TV+ / Infuse style frameless luminous title with dual cinema shadow & true source dynamic range (`[A-13, A-18, MAC-P3-01, R11-A-P2-03]`)
            VStack(alignment: .leading, spacing: 2) {
                Text(coordinator.nowPlayingItem?.title ?? "正在播放")
                    .font(.system(size: isMiniFloatWindow ? 13 : (isShortLandscape ? 14.5 : 15.5), weight: .bold))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .lineLimit(1)
                    .truncationMode(.tail)
                    .cinemaDualTextShadow()

                if !isMiniFloatWindow {
                    HStack(spacing: 6) {
                        if let ep = coordinator.nowPlayingEpisode {
                            Text("\(ep.codeLabel) · \(ep.title)")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.98))
                                .lineLimit(1)
                                .truncationMode(.tail)
                                .cinemaDualTextShadow()
                        }
                        if let src = coordinator.nowPlayingSource {
                            if coordinator.nowPlayingEpisode != nil {
                                Text("·")
                                    .font(.system(size: 12, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.85))
                                    .cinemaDualTextShadow()
                            }
                            let rangeBadge: String = {
                                if let srcDR = src.dynamicRangeBadge, !srcDR.isEmpty {
                                    return srcDR
                                }
                                if !engine.diagnostics.transferGamma.isEmpty {
                                    if engine.diagnostics.transferGamma.localizedCaseInsensitiveContains("Dolby") {
                                        return "Dolby Vision"
                                    }
                                    if engine.diagnostics.transferGamma.localizedCaseInsensitiveContains("PQ") {
                                        return "HDR10"
                                    }
                                    if engine.diagnostics.transferGamma.localizedCaseInsensitiveContains("HLG") {
                                        return "HLG"
                                    }
                                }
                                #if os(macOS)
                                return engine.toneMappingMode.badgeLabel
                                #else
                                return "SDR"
                                #endif
                            }()
                            Text("\(src.resolutionBadge) · \(rangeBadge)")
                                .font(.system(size: isShortLandscape ? 11 : 12, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.98))
                                .lineLimit(1)
                                .fixedSize(horizontal: true, vertical: false)
                                .cinemaDualTextShadow()
                        }
                    }
                }
            }
            .padding(.horizontal, 4)
            .frame(maxWidth: isMobileLandscapeStyle ? 460 : 540, alignment: .leading)
            .layoutPriority(-1)

            Spacer(minLength: 8)

            if let airPlayButtonBuilder {
                let routeActive = coordinator.isExternalAudioRouteActive
                ZStack {
                    topIconWellSurface(isActive: routeActive) {
                        Image(systemName: "airplayaudio")
                            .font(.system(size: 14.5, weight: .semibold))
                            .foregroundStyle(routeActive ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                    }
                    .allowsHitTesting(false)
                    airPlayButtonBuilder()
                        .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                }
                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
            }

            if isMobileLandscapeStyle {
                Button {
                    coordinator.isPlayerTouchLocked = true
                } label: {
                    topIconWellSurface {
                        Image(systemName: "lock")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                    }
                }
                .obsidianGlassButton()
                .accessibilityLabel("锁定屏幕防误触")
            } else {
                // Decoupled Float-on-Top (`⌘⇧T`, preserves window size) vs. Mini Floating Window (`⌘⇧M`, shrinks to 480x270) (`[A9-P1-01]`)!
                Button {
                    coordinator.isFloatOnTopEnabled.toggle()
                    coordinator.emitTransientPlayerHUD(
                        systemImage: coordinator.isFloatOnTopEnabled ? "pin.fill" : "pin.slash",
                        text: coordinator.isFloatOnTopEnabled ? "已开启窗口置顶" : "已取消窗口置顶"
                    )
                } label: {
                    topIconWellSurface(isActive: coordinator.isFloatOnTopEnabled) {
                        Image(systemName: coordinator.isFloatOnTopEnabled ? "pin.fill" : "pin")
                            .font(.system(size: 13.5, weight: .semibold))
                            .foregroundStyle(coordinator.isFloatOnTopEnabled ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                    }
                }
                .obsidianGlassButton()
                .help(coordinator.isFloatOnTopEnabled ? "取消窗口置顶 (⌘⇧T)" : "保持当前窗口置顶 (⌘⇧T)")
                .accessibilityLabel(coordinator.isFloatOnTopEnabled ? "取消窗口置顶" : "保持当前窗口置顶")

                if !isMiniFloatWindow {
                    Button {
                        coordinator.toggleMiniPlayerMode()
                    } label: {
                        topIconWellSurface(isActive: coordinator.isMiniPlayerModeEnabled) {
                            // Clear bottom-right mini-window symbol distinct from PiP (`[B-P3-01]`)
                            Image(systemName: coordinator.isMiniPlayerModeEnabled ? "macwindow" : "rectangle.inset.bottomright.filled")
                                .font(.system(size: 13.5, weight: .semibold))
                                .foregroundStyle(coordinator.isMiniPlayerModeEnabled ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                        }
                    }
                    .obsidianGlassButton()
                    .help(coordinator.isMiniPlayerModeEnabled ? "还原标准播放窗口 (⌘⇧M)" : "切换右下角迷你悬浮小窗 (⌘⇧M)")
                    .accessibilityLabel("切换迷你悬浮小窗")

                    Button {
                        Task { await coordinator.captureCurrentFrameWithFeedback() }
                    } label: {
                        topIconWellSurface {
                            Image(systemName: "camera.fill")
                                .font(.system(size: 13.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                        }
                    }
                    .obsidianGlassButton()
                    .help("保存无损画面截帧至图片文件夹 (⌘S)")
                    .accessibilityLabel("保存无损截帧")
                }
            }

            // Real System AVPictureInPictureController button (on-demand handoff on macOS, zero background dual-stream!)
            let canShowPiP = pipController.isSupportedAndReady || pipController.isActive || engine.canEnterSystemPiPOnDemand
            if canShowPiP && !isMiniFloatWindow {
                Button {
                    coordinator.togglePictureInPicture()
                } label: {
                    topIconWellSurface {
                        Image(systemName: pipController.isActive ? "pip.exit" : "pip.enter")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(pipController.isActive ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                    }
                }
                .obsidianGlassButton()
                .help(pipController.isActive ? "退出系统画中画" : "开启系统画中画")
                .accessibilityLabel("画中画")
            }

            // Unified 36x36 Top-Right Quality/Timer Sliders Icon (Dark-obsidian glass active ring, NEVER whitewash on snow — `[B8-P2-01]`!)
            let qualityTabActive = coordinator.isPlayerInspectorVisible && inspectorTab == .qualityAndDiagnostics
            if !isMiniFloatWindow {
                Button {
                    openInspector(on: .qualityAndDiagnostics)
                } label: {
                    topIconWellSurface(isActive: qualityTabActive) {
                        Image(systemName: "slider.horizontal.3")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(qualityTabActive ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                    }
                }
                .obsidianGlassButton()
                .help("画质、倍速与睡眠定时面板")
                .accessibilityLabel("播放设置面板")
            }
        }
    }

    // MARK: - macOS Desktop Centered Liquid-Glass HUD Dock (IINA / Apple TV+ Craft + 1-Tap Direct Buttons!)

    private func timecodeMicroPill(_ text: String, fontSize: CGFloat = 12) -> some View {
        Text(text)
            .font(.system(size: fontSize, weight: .semibold))
            .monospacedDigit()
            .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.98))
            .padding(.horizontal, 7)
            .padding(.vertical, 2.5)
            .background(
                LiquidGlassCapsuleBackground(cornerRadius: 6, tintOpacity: 0.68)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 6, style: .continuous)
                    .strokeBorder(Color.white.opacity(0.18), lineWidth: 0.7)
            )
    }

    private var customSlimVolumeBar: some View {
        GeometryReader { geo in
            let w = max(1, geo.size.width)
            let vol = engine.isMuted ? 0.0 : min(100.0, max(0.0, engine.volumePercent)) / 100.0
            let trackH: CGFloat = isHoveringVolumeBar ? 5.0 : 4.0
            let knobSize: CGFloat = isHoveringVolumeBar ? 13.0 : 11.0
            ZStack(alignment: .leading) {
                Capsule()
                    .fill(Color.white.opacity(isHoveringVolumeBar ? 0.32 : 0.24))
                    .frame(height: trackH)
                Capsule()
                    .fill(Color.white.opacity(0.95))
                    .frame(width: max(trackH, w * CGFloat(vol)), height: trackH)
                Circle()
                    .fill(Color.white)
                    .frame(width: knobSize, height: knobSize)
                    .shadow(color: Color.black.opacity(0.45), radius: 2, x: 0, y: 1)
                    .offset(x: max(0, min(w - knobSize, w * CGFloat(vol) - knobSize * 0.5)))
            }
            .frame(maxHeight: .infinity)
            .padding(.vertical, 14)
            .contentShape(Rectangle())
            .padding(.vertical, -14)
            .onHover { isHoveringVolumeBar = $0 }
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        // Keep HUD alive while dragging the volume slider (`[R11-B-P3-3]`)!
                        hudAutoHideTask?.cancel()
                        let pct = min(100.0, max(0.0, Double(value.location.x / w) * 100.0))
                        engine.setVolume(pct)
                    }
                    .onEnded { _ in
                        scheduleHUDAutoHide()
                    }
            )
        }
        .frame(width: 68, height: ObsidianMetrics.minTouchTarget)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("音量调节")
        .accessibilityValue("\(Int(engine.isMuted ? 0 : engine.volumePercent.rounded()))%")
        .accessibilityAdjustableAction { dir in
            switch dir {
            case .increment: engine.setVolume(engine.volumePercent + 5)
            case .decrement: engine.setVolume(engine.volumePercent - 5)
            @unknown default: break
            }
        }
    }

    private func desktopFloatingHUDDock(availableDockWidth: CGFloat = 760) -> some View {
        // Strict progressive fallback thresholds guarantee ZERO 3-zone ZStack overlap across ALL widths (`[B-P1-02, R11-B-P3-2]`)!
        let isConstrainedDock = availableDockWidth < 710
        let isUltraTightDock = availableDockWidth < 560
        return VStack(spacing: 10) {
            contextualSkipAndNextRow()
                .frame(maxWidth: ObsidianMetrics.desktopHudDockMaxWidth)

            LiquidGlassPanel(cornerRadius: 18, padding: isConstrainedDock ? 10 : 12, tintOpacity: 0.14) {
                VStack(spacing: 8) {
                    HStack(spacing: 12) {
                        Text(Self.formatTimecode(displayedTimeSec))
                            .font(.system(size: 12, weight: .semibold))
                            .monospacedDigit()
                            .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.94))
                            .lineLimit(1)
                            .fixedSize(horizontal: true, vertical: false)

                        // Balanced 26pt row height with extended vertical hit padding eliminates 33.5pt top-heavy Dock void (`[R13-B-P2-01]`)!
                        accessibleScrubBar(trackHeight: 5, knobSize: 13, hitPaddingTop: 10, hitPaddingBottom: 10)
                            .frame(height: 26)

                        Text("-\(Self.formatTimecode(max(0, effectiveDuration - displayedTimeSec)))")
                            .font(.system(size: 12, weight: .semibold))
                            .monospacedDigit()
                            .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.94))
                            .lineLimit(1)
                            .fixedSize(horizontal: true, vertical: false)
                    }

                    // Three-Zone Symmetric ZStack: guarantees the pure-white Play/Pause circle sits at EXACT 0pt geometric center (`[B-P1-03]`)!
                    ZStack {
                        // Left Zone: Volume + Speed (gracefully hides volume bar on < 680pt Dock to prevent center overlap!)
                        HStack(spacing: isConstrainedDock ? 4 : 8) {
                            Button {
                                engine.setMuted(!engine.isMuted)
                            } label: {
                                Image(systemName: engine.isMuted || engine.volumePercent < 1 ? "speaker.slash.fill" : "speaker.wave.2.fill")
                                    .font(.system(size: 14.5, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .higTouchTarget()
                            }
                            .obsidianGlassButton()
                            .help(engine.isMuted ? "取消静音 (M)" : "静音 (M)")
                            .accessibilityLabel(engine.isMuted ? "取消静音" : "静音")

                            if !isConstrainedDock {
                                customSlimVolumeBar
                                    .help("调节音量 (↑ / ↓)")
                            }

                            if !isUltraTightDock {
                                Menu {
                                    ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                                        Button {
                                            engine.setSpeed(spd)
                                        } label: {
                                            HStack {
                                                Text("\(Self.formatPlaybackSpeed(spd)) 倍速")
                                                if abs(engine.playbackSpeed - spd) < 0.01 {
                                                    Image(systemName: "checkmark")
                                                }
                                            }
                                        }
                                    }
                                } label: {
                                    Text(Self.formatPlaybackSpeed(engine.playbackSpeed))
                                        .font(.system(size: 12.5, weight: .bold))
                                        .monospacedDigit()
                                        .foregroundStyle(engine.playbackSpeed == 1.0 ? ObsidianPalette.textPrimary.opacity(0.92) : ObsidianPalette.accentGold)
                                        .lineLimit(1)
                                        .fixedSize(horizontal: true, vertical: false)
                                        .padding(.horizontal, 8)
                                        .frame(minHeight: 32)
                                        .background(Color.white.opacity(0.08), in: Capsule())
                                        .higTouchTarget(minWidth: 50, minHeight: ObsidianMetrics.minTouchTarget)
                                }
                                .menuStyle(.button)
                                .obsidianGlassButton()
                                .menuIndicator(.hidden)
                                .help("切换播放倍速 ([ / ])")
                                .accessibilityLabel("播放倍速")
                                .accessibilityValue(Self.formatPlaybackSpeed(engine.playbackSpeed))
                            }
                            Spacer(minLength: 0)
                        }

                        // Exact Geometric Center Zone: Transport Core (Prev / -10s / Play / +10s / Next)
                        HStack(spacing: isConstrainedDock ? 4 : 6) {
                            if coordinator.nowPlayingItem?.kind == .series && !isUltraTightDock {
                                let hasPrev = coordinator.canPlayPreviousEpisode
                                Button {
                                    coordinator.triggerPreviousEpisode()
                                } label: {
                                    Image(systemName: "backward.end.fill")
                                        .font(.system(size: 14.5, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textPrimary.opacity(hasPrev ? 1.0 : 0.36))
                                        .higTouchTarget()
                                }
                                .obsidianGlassButton()
                                .disabled(!hasPrev)
                                .help("播放上一集 (P)")
                                .accessibilityLabel("播放上一集")
                            }

                            Button {
                                engine.seekRelative(by: -10)
                            } label: {
                                Image(systemName: "gobackward.10")
                                    .font(.system(size: 17, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .higTouchTarget()
                            }
                            .obsidianGlassButton()
                            .help("快退 10 秒 (←)")
                            .accessibilityLabel("快退 10 秒")

                            Button {
                                engine.togglePlayPause()
                                if !engine.state.isActivePlaying {
                                    coordinator.nowPlaying.notifyManualPause()
                                }
                            } label: {
                                Image(systemName: engine.state.isActivePlaying ? "pause.fill" : "play.fill")
                                    .font(.system(size: 19, weight: .bold))
                                    .offset(x: engine.state.isActivePlaying ? 0 : 1.5)
                                    .foregroundStyle(ObsidianPalette.ctaText)
                                    .frame(width: 44, height: 44)
                                    .background(ObsidianPalette.ctaFill, in: Circle())
                                    .shadow(color: Color.black.opacity(0.35), radius: 8, x: 0, y: 3)
                                    .higTouchTarget()
                            }
                            .obsidianPrimaryCTAButton()
                            .help(engine.state.isActivePlaying ? "暂停 (Space)" : "播放 (Space)")
                            .accessibilityLabel(engine.state.isActivePlaying ? "暂停" : "播放")

                            Button {
                                engine.seekRelative(by: 10)
                            } label: {
                                Image(systemName: "goforward.10")
                                    .font(.system(size: 17, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .higTouchTarget()
                            }
                            .obsidianGlassButton()
                            .help("快进 10 秒 (→)")
                            .accessibilityLabel("快进 10 秒")

                            if coordinator.nowPlayingItem?.kind == .series && !isUltraTightDock {
                                let hasNext = coordinator.canPlayNextEpisode
                                Button {
                                    coordinator.triggerNextEpisode()
                                } label: {
                                    Image(systemName: "forward.end.fill")
                                        .font(.system(size: 15, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textPrimary.opacity(hasNext ? 1.0 : 0.36))
                                        .higTouchTarget()
                                }
                                .obsidianGlassButton()
                                .disabled(!hasNext)
                                .help("播放下一集 (N)")
                                .accessibilityLabel("播放下一集")
                            }
                        }

                        // Right Zone: Direct Access Pills (auto-condense to crisp icon pills on constrained Dock `< 680pt`!) + Fullscreen
                        HStack(spacing: isConstrainedDock ? 4 : 6) {
                            Spacer(minLength: 0)

                            let tracksOpen = coordinator.isPlayerInspectorVisible && inspectorTab == .tracks
                            Button {
                                openInspector(on: .tracks)
                            } label: {
                                HStack(spacing: 5) {
                                    Image(systemName: "captions.bubble")
                                        .font(.system(size: isConstrainedDock ? 13.5 : 12, weight: .semibold))
                                    if !isConstrainedDock {
                                        Text("音轨字幕")
                                            .font(.system(size: 12, weight: .semibold))
                                            .lineLimit(1)
                                    }
                                }
                                .fixedSize(horizontal: true, vertical: false)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, isConstrainedDock ? 0 : 10)
                                .frame(minWidth: isConstrainedDock ? 34 : nil, minHeight: 32)
                                .background(Color.white.opacity(tracksOpen ? 0.20 : 0.08), in: Capsule())
                                .overlay(
                                    Capsule().strokeBorder(
                                        tracksOpen ? Color.white.opacity(0.44) : Color.clear,
                                        lineWidth: 0.9
                                    )
                                )
                                .higTouchTarget(minWidth: isConstrainedDock ? ObsidianMetrics.minTouchTarget : 82, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                            .fixedSize(horizontal: true, vertical: false)
                            .help("切换音轨、ASS 字幕或挂载本地字幕")
                            .accessibilityLabel("音轨字幕")

                            if coordinator.nowPlayingItem?.kind == .series && !isUltraTightDock {
                                let epsOpen = coordinator.isPlayerInspectorVisible && inspectorTab == .episodes
                                Button {
                                    openInspector(on: .episodes)
                                } label: {
                                    HStack(spacing: 5) {
                                        Image(systemName: "list.bullet.rectangle")
                                            .font(.system(size: isConstrainedDock ? 13.5 : 12, weight: .semibold))
                                        if !isConstrainedDock {
                                            Text("选集")
                                                .font(.system(size: 12, weight: .semibold))
                                                .lineLimit(1)
                                        }
                                    }
                                    .fixedSize(horizontal: true, vertical: false)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, isConstrainedDock ? 0 : 10)
                                    .frame(minWidth: isConstrainedDock ? 34 : nil, minHeight: 32)
                                    .background(Color.white.opacity(epsOpen ? 0.20 : 0.08), in: Capsule())
                                    .overlay(
                                        Capsule().strokeBorder(
                                            epsOpen ? Color.white.opacity(0.44) : Color.clear,
                                            lineWidth: 0.9
                                        )
                                    )
                                    .higTouchTarget(minWidth: isConstrainedDock ? ObsidianMetrics.minTouchTarget : 60, minHeight: ObsidianMetrics.minTouchTarget)
                                }
                                .obsidianGlassButton()
                                .fixedSize(horizontal: true, vertical: false)
                                .help("分季选集")
                                .accessibilityLabel("分季选集")
                            }

                            if let onToggleFullscreen {
                                Button(action: onToggleFullscreen) {
                                    Image(systemName: "arrow.up.left.and.arrow.down.right")
                                        .font(.system(size: 14.5, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .higTouchTarget()
                                }
                                .obsidianGlassButton()
                                .help("切换全屏 (F)")
                                .accessibilityLabel("切换全屏")
                            }
                        }
                    }
                }
            }
            .frame(maxWidth: ObsidianMetrics.desktopHudDockMaxWidth)
        }
    }

    // MARK: - Mobile / iPad Landscape Bottom Controls (High-Luminance Resilient)

    private var mobileLandscapeBottomControls: some View {
        VStack(alignment: .leading, spacing: 8) {
            contextualSkipAndNextRow()

            HStack(spacing: 10) {
                timecodeMicroPill(Self.formatTimecode(displayedTimeSec))

                accessibleScrubBar(trackHeight: 5, knobSize: 13)
                    .frame(height: 44)

                timecodeMicroPill("-\(Self.formatTimecode(max(0, effectiveDuration - displayedTimeSec)))")
            }

            HStack(spacing: 10) {
                if coordinator.nowPlayingItem?.kind == .series {
                    let hasPrev = coordinator.canPlayPreviousEpisode
                    Button {
                        coordinator.triggerPreviousEpisode()
                        scheduleHUDAutoHide()
                    } label: {
                        Image(systemName: "backward.end.fill")
                            .font(.system(size: 14.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary.opacity(hasPrev ? 1.0 : 0.36))
                            .frame(width: 38, height: 38)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                    .clipShape(Circle())
                            )
                            .overlay(Circle().strokeBorder(Color.white.opacity(0.18), lineWidth: 0.7))
                            .higTouchTarget()
                    }
                    .obsidianGlassButton()
                    .disabled(!hasPrev)
                    .accessibilityLabel("播放上一集")
                }

                Button {
                    engine.seekRelative(by: -10)
                    scheduleHUDAutoHide()
                } label: {
                    Image(systemName: "gobackward.10")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(width: 38, height: 38)
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                .clipShape(Circle())
                        )
                        .overlay(Circle().strokeBorder(Color.white.opacity(0.18), lineWidth: 0.7))
                        .higTouchTarget()
                }
                .obsidianGlassButton()
                .accessibilityLabel("快退 10 秒")

                Button {
                    engine.togglePlayPause()
                    if !engine.state.isActivePlaying {
                        coordinator.nowPlaying.notifyManualPause()
                    }
                    scheduleHUDAutoHide()
                } label: {
                    Image(systemName: engine.state.isActivePlaying ? "pause.fill" : "play.fill")
                        .font(.system(size: 19, weight: .bold))
                        .offset(x: engine.state.isActivePlaying ? 0 : 1.5)
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .frame(width: 44, height: 44)
                        .background(ObsidianPalette.ctaFill, in: Circle())
                        .shadow(color: Color.black.opacity(0.45), radius: 8, x: 0, y: 3)
                }
                .obsidianPrimaryCTAButton()
                .accessibilityLabel(engine.state.isActivePlaying ? "暂停" : "播放")

                Button {
                    engine.seekRelative(by: 10)
                    scheduleHUDAutoHide()
                } label: {
                    Image(systemName: "goforward.10")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(width: 38, height: 38)
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                .clipShape(Circle())
                        )
                        .overlay(Circle().strokeBorder(Color.white.opacity(0.18), lineWidth: 0.7))
                        .higTouchTarget()
                }
                .obsidianGlassButton()
                .accessibilityLabel("快进 10 秒")

                if coordinator.nowPlayingItem?.kind == .series {
                    let hasNext = coordinator.canPlayNextEpisode
                    Button {
                        coordinator.triggerNextEpisode()
                        scheduleHUDAutoHide()
                    } label: {
                        Image(systemName: "forward.end.fill")
                            .font(.system(size: 14.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary.opacity(hasNext ? 1.0 : 0.36))
                            .frame(width: 38, height: 38)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                    .clipShape(Circle())
                            )
                            .overlay(Circle().strokeBorder(Color.white.opacity(0.18), lineWidth: 0.7))
                            .higTouchTarget()
                    }
                    .obsidianGlassButton()
                    .disabled(!hasNext)
                    .accessibilityLabel("播放下一集")
                }

                Menu {
                    ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                        Button("\(Self.formatPlaybackSpeed(spd)) 倍速") {
                            engine.setSpeed(spd)
                        }
                    }
                } label: {
                    Text(Self.formatPlaybackSpeed(engine.playbackSpeed))
                        .font(.system(size: 12, weight: .bold))
                        .monospacedDigit()
                        .foregroundStyle(engine.playbackSpeed == 1.0 ? ObsidianPalette.textPrimary : ObsidianPalette.accentGold)
                        .padding(.horizontal, 11)
                        .frame(minHeight: 36)
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                .clipShape(Capsule())
                        )
                        .overlay(Capsule().strokeBorder(Color.white.opacity(0.18), lineWidth: 0.7))
                        .higTouchTarget(minWidth: 54, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("播放倍速")
                .accessibilityValue(Self.formatPlaybackSpeed(engine.playbackSpeed))

                Spacer()

                let mTracksOpen = coordinator.isPlayerInspectorVisible && inspectorTab == .tracks
                Button {
                    openInspector(on: .tracks)
                } label: {
                    Label("音轨字幕", systemImage: "captions.bubble")
                        .font(.system(size: 12, weight: .semibold))
                        .lineLimit(1)
                        .fixedSize(horizontal: true, vertical: false)
                        .foregroundStyle(mTracksOpen ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                        .padding(.horizontal, 12)
                        .frame(minHeight: 36)
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: mTracksOpen ? 0.66 : 0.50)
                                .clipShape(Capsule())
                        )
                        .overlay(
                            Capsule().strokeBorder(
                                mTracksOpen ? ObsidianPalette.accentGold.opacity(0.85) : Color.white.opacity(0.18),
                                lineWidth: mTracksOpen ? 1.15 : 0.7
                            )
                        )
                        .higTouchTarget(minWidth: 82, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(mTracksOpen ? [.isButton, .isSelected] : .isButton)

                if coordinator.nowPlayingItem?.kind == .series {
                    let mEpsOpen = coordinator.isPlayerInspectorVisible && inspectorTab == .episodes
                    Button {
                        openInspector(on: .episodes)
                    } label: {
                        Label("选集", systemImage: "list.bullet.rectangle")
                            .font(.system(size: 12, weight: .semibold))
                            .lineLimit(1)
                            .fixedSize(horizontal: true, vertical: false)
                            .foregroundStyle(mEpsOpen ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 36)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: mEpsOpen ? 0.66 : 0.50)
                                    .clipShape(Capsule())
                            )
                            .overlay(
                                Capsule().strokeBorder(
                                    mEpsOpen ? ObsidianPalette.accentGold.opacity(0.85) : Color.white.opacity(0.18),
                                    lineWidth: mEpsOpen ? 1.15 : 0.7
                                )
                            )
                            .higTouchTarget(minWidth: 62, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(mEpsOpen ? [.isButton, .isSelected] : .isButton)
                }

                // On iPhone Landscape fullscreen, top-left already has explicit `⌄ 退出全屏`, so convert bottom-right
                // into a 1-tap Fit / Fill Aspect Ratio toggle; on iPad Portrait, show semantic Companion Split glyph (`[R12-A-P2-04]`)!
                if isMobileLandscapeStyle {
                    if onToggleFullscreen != nil && topSafeInset >= 24 {
                        // iPad Portrait fullscreen -> toggle 16:9 Portrait Companion Episodes panel
                        Button {
                            onToggleFullscreen?()
                        } label: {
                            Image(systemName: "rectangle.bottomhalf.inset.filled")
                                .font(.system(size: 14.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 38, height: 38)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                        .clipShape(Circle())
                                )
                                .overlay(Circle().strokeBorder(Color.white.opacity(0.18), lineWidth: 0.7))
                                .higTouchTarget()
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("切换竖屏选集伴随面板")
                    } else {
                        let isFill = (engine.aspectMode == .fill)
                        Button {
                            let next: FramaAspectMode = isFill ? .fit : .fill
                            coordinator.updateAspectModePreference(next)
                            coordinator.emitTransientPlayerHUD(
                                systemImage: next == .fill ? "arrow.up.left.and.arrow.down.right" : "aspectratio",
                                text: next == .fill ? "画面比例：裁切铺满" : "画面比例：原始适应"
                            )
                        } label: {
                            Image(systemName: "aspectratio")
                                .font(.system(size: 14.5, weight: .semibold))
                                .foregroundStyle(isFill ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                                .frame(width: 38, height: 38)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                        .clipShape(Circle())
                                )
                                .overlay(
                                    Circle().strokeBorder(
                                        isFill ? ObsidianPalette.accentGold.opacity(0.80) : Color.white.opacity(0.18),
                                        lineWidth: isFill ? 1.0 : 0.7
                                    )
                                )
                                .higTouchTarget()
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(isFill ? "切换原始画面比例" : "切换裁切铺满画面")
                    }
                } else if let onToggleFullscreen {
                    Button(action: onToggleFullscreen) {
                        Image(systemName: "arrow.down.right.and.arrow.up.left")
                            .font(.system(size: 14.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: 38, height: 38)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                    .clipShape(Circle())
                            )
                            .overlay(Circle().strokeBorder(Color.white.opacity(0.18), lineWidth: 0.7))
                            .higTouchTarget()
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("退出全屏播放")
                }
            }
        }
    }

    // Dark-obsidian high-contrast Skip Intro [introStart, introEnd) & Credits-Window Next Episode pills!
    private func contextualSkipAndNextRow(compactInline: Bool = false) -> some View {
        let visualHeight: CGFloat = compactInline ? 28 : 38
        let fontSize: CGFloat = compactInline ? 11.5 : 12.5
        let hPad: CGFloat = compactInline ? 11 : 14
        return HStack {
            let introStart = coordinator.nowPlayingEpisode?.introStartSec ?? coordinator.nowPlayingItem?.introStartSec ?? 0
            let introEnd = coordinator.nowPlayingEpisode?.introEndSec ?? coordinator.nowPlayingItem?.introEndSec ?? 0
            let isWithinIntroWindow = introEnd > introStart && displayedTimeSec >= introStart && displayedTimeSec < introEnd
            if isWithinIntroWindow && (!coordinator.hasSkippedIntroForCurrentSession || coordinator.autoSkipUndoneForCurrentSession) {
                Button {
                    coordinator.skipIntroWithUndo()
                } label: {
                    Label("跳过片头", systemImage: "forward.end.fill")
                        .font(.system(size: fontSize, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, hPad)
                        .frame(height: visualHeight)
                        .background(
                            Color(red: 14 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(0.84),
                            in: Capsule()
                        )
                        .overlay(Capsule().strokeBorder(Color.white.opacity(0.26), lineWidth: 0.9))
                        .shadow(color: Color.black.opacity(0.45), radius: 8, x: 0, y: 3)
                        .higTouchTarget(minWidth: compactInline ? 84 : 96, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
            }

            Spacer()

            let creditsStart = coordinator.nowPlayingEpisode?.creditsStartSec ?? max(0, effectiveDuration - 90)
            let isNearCreditsWindow = effectiveDuration > 0 && (displayedTimeSec >= creditsStart || (effectiveDuration - displayedTimeSec) <= 90)
            if let countdown = coordinator.autoNextCountdownRemainingSec {
                HStack(spacing: 8) {
                    Button {
                        coordinator.confirmImmediateNextFromCountdown()
                    } label: {
                        Label("即将下一集 (\(countdown)s)", systemImage: "forward.end.alt.fill")
                            .font(.system(size: compactInline ? 11.5 : 12, weight: .bold))
                            .foregroundStyle(ObsidianPalette.ctaText)
                            .padding(.horizontal, compactInline ? 11 : 13)
                            .frame(height: compactInline ? 28 : 36)
                            .background(ObsidianPalette.ctaFill, in: Capsule())
                            .higTouchTarget(minWidth: 104, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    .obsidianPrimaryCTAButton()

                    Button {
                        coordinator.cancelAutoNextCountdown()
                    } label: {
                        Text("看完片尾")
                            .font(.system(size: compactInline ? 11.5 : 12, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, compactInline ? 10 : 11)
                            .frame(height: compactInline ? 28 : 36)
                            .background(
                                Color(red: 14 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(0.84),
                                in: Capsule()
                            )
                            .overlay(Capsule().strokeBorder(Color.white.opacity(0.24), lineWidth: 0.8))
                            .higTouchTarget(minWidth: 68, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    .obsidianGlassButton()
                }
            } else if coordinator.nowPlayingItem?.kind == .series && isNearCreditsWindow && coordinator.canPlayNextEpisode {
                Button {
                    coordinator.triggerNextEpisode()
                } label: {
                    Label("下一集", systemImage: "forward.end.alt.fill")
                        .font(.system(size: fontSize, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, hPad)
                        .frame(height: visualHeight)
                        .background(
                            Color(red: 14 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(0.84),
                            in: Capsule()
                        )
                        .overlay(Capsule().strokeBorder(Color.white.opacity(0.24), lineWidth: 0.8))
                        .higTouchTarget(minWidth: compactInline ? 76 : 84, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
            }
        }
    }

    // MARK: - High-Luminance Dual-Track Scrub Bar with Hover Preview, Cancellation-Safe GestureState & VoiceOver!

    private func accessibleScrubBar(
        trackHeight: CGFloat,
        knobSize: CGFloat,
        hitPaddingTop: CGFloat = 14,
        hitPaddingBottom: CGFloat = 14
    ) -> some View {
        GeometryReader { barGeo in
            let width = max(1, barGeo.size.width)
            let fraction = min(1.0, max(0.0, displayedTimeSec / max(1, effectiveDuration)))
            let bufferFraction = min(1.0, max(fraction, engine.bufferedTimeSec / max(1, effectiveDuration)))
            let introStart = coordinator.nowPlayingEpisode?.introStartSec ?? coordinator.nowPlayingItem?.introStartSec ?? 0
            let introEnd = coordinator.nowPlayingEpisode?.introEndSec ?? coordinator.nowPlayingItem?.introEndSec ?? 0
            let isHoveringTrack = hoverPreviewFraction != nil && !isScrubbing
            let effectiveTrackH: CGFloat = (isScrubbing || isHoveringTrack) ? trackHeight + 1.6 : trackHeight

            ZStack(alignment: .leading) {
                // Dark outer halo guarantees crisp track visibility even on pure white snowfields (#FFFFFF)!
                Capsule()
                    .fill(Color.black.opacity(0.52))
                    .frame(height: effectiveTrackH + 2.5)

                Capsule()
                    .fill(Color.white.opacity(0.26))
                    .frame(height: effectiveTrackH)

                // Buffered ahead range
                Capsule()
                    .fill(Color.white.opacity(0.45))
                    .frame(width: max(effectiveTrackH, width * CGFloat(bufferFraction)), height: effectiveTrackH)

                // Intro chapter highlight segment
                if introEnd > introStart && effectiveDuration > 0 {
                    let startX = width * CGFloat(introStart / effectiveDuration)
                    let segW = max(4, width * CGFloat((introEnd - introStart) / effectiveDuration))
                    Capsule()
                        .fill(ObsidianPalette.accentGold.opacity(0.55))
                        .frame(width: segW, height: effectiveTrackH)
                        .offset(x: startX)
                }

                // Active elapsed bar
                Capsule()
                    .fill(ObsidianPalette.accentGold)
                    .frame(width: max(effectiveTrackH + 2, width * CGFloat(fraction)), height: effectiveTrackH)

                let currentKnob = isScrubbing ? knobSize + 4 : (isHoveringTrack ? knobSize + 1.5 : knobSize)
                Circle()
                    .fill(Color.white)
                    .frame(width: currentKnob, height: currentKnob)
                    .overlay(Circle().strokeBorder(Color.black.opacity(0.72), lineWidth: 1.5))
                    .shadow(color: Color.black.opacity(0.82), radius: 3.5, x: 0, y: 1)
                    .offset(x: max(0, min(width - currentKnob, width * CGFloat(fraction) - currentKnob * 0.5)))

                let previewRatio: Double? = isScrubbing ? fraction : hoverPreviewFraction
                if let previewRatio {
                    let previewSec = previewRatio * effectiveDuration
                    let timeText = Self.formatTimecode(previewSec)
                    let bubbleW: CGFloat = timeText.count >= 7 ? 74 : 58
                    Text(timeText)
                        .font(.system(size: 11.5, weight: .bold))
                        .monospacedDigit()
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 9)
                        .padding(.vertical, 4)
                        .background(
                            Capsule()
                                .fill(Color(red: 10 / 255.0, green: 10 / 255.0, blue: 16 / 255.0).opacity(0.88))
                        )
                        .overlay(Capsule().strokeBorder(Color.white.opacity(0.24), lineWidth: 0.7))
                        .offset(
                            x: max(0, min(width - bubbleW, width * CGFloat(previewRatio) - bubbleW * 0.5)),
                            y: -26
                        )
                        .allowsHitTesting(false)
                }
            }
            .frame(maxHeight: .infinity)
            .padding(.top, hitPaddingTop)
            .padding(.bottom, hitPaddingBottom)
            .contentShape(Rectangle())
            .padding(.top, -hitPaddingTop)
            .padding(.bottom, -hitPaddingBottom)
            #if os(macOS)
            .onContinuousHover { phase in
                switch phase {
                case .active(let pt):
                    hoverPreviewFraction = min(1.0, max(0.0, Double(pt.x / width)))
                case .ended:
                    hoverPreviewFraction = nil
                }
            }
            #endif
            .gesture(
                DragGesture(minimumDistance: 0)
                    .updating($isBarScrubGestureLive) { _, state, _ in
                        state = true
                    }
                    .onChanged { value in
                        isScrubbing = true
                        hudAutoHideTask?.cancel()
                        let ratio = min(1.0, max(0.0, Double(value.location.x / width)))
                        scrubPreviewSec = ratio * effectiveDuration
                    }
                    .onEnded { value in
                        let ratio = min(1.0, max(0.0, Double(value.location.x / width)))
                        let target = ratio * effectiveDuration
                        isScrubbing = false
                        engine.seek(to: target, userInitiated: true)
                        scheduleHUDAutoHide()
                    }
            )
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("播放进度")
        .accessibilityValue("已播放 \(Self.formatTimecode(displayedTimeSec))，总时长 \(Self.formatTimecode(effectiveDuration))")
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment:
                engine.seekRelative(by: 10)
            case .decrement:
                engine.seekRelative(by: -10)
            @unknown default:
                break
            }
        }
    }

    // MARK: - Compact Rounded Liquid-Glass Floating Inspector (324pt Mobile / 344pt Desktop, 100% >= 44pt Targets)

    private var floatingInspectorDrawer: some View {
        LiquidGlassPanel(cornerRadius: 18, padding: 13, tintOpacity: 0.18) {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    // Concentric Segmented Well: 36pt outer track (`R=11`, 3pt equal inset) + 30pt inner highlight (`R=8`, `11-3=8`)
                    // while preserving a full 44pt transparent hit envelope (`[R13-B-P1-04]`)!
                    HStack(spacing: 3) {
                        ForEach(availableTabs) { tab in
                            let selected = inspectorTab == tab
                            Button {
                                inspectorTab = tab
                            } label: {
                                Text(tab.rawValue)
                                    .font(.system(size: 12, weight: selected ? .bold : .medium))
                                    .foregroundStyle(selected ? ObsidianPalette.textPrimary : ObsidianPalette.textPrimary.opacity(0.76))
                                    .lineLimit(1)
                                    .minimumScaleFactor(0.80)
                                    .padding(.horizontal, 6)
                                    .frame(maxWidth: .infinity)
                                    .frame(height: 30)
                                    .background(
                                        selected ? Color.white.opacity(0.20) : Color.clear,
                                        in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                                    )
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(
                                            selected ? Color.white.opacity(0.32) : Color.clear,
                                            lineWidth: 0.75
                                        )
                                    )
                                    .padding(.vertical, -7)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .contentShape(Rectangle())
                                    .padding(.vertical, -4)
                            }
                            .obsidianGlassButton(cornerRadius: 8)
                            .accessibilityAddTraits(selected ? [.isButton, .isSelected] : .isButton)
                        }
                    }
                    .padding(3)
                    .frame(height: 36)
                    .background(Color.black.opacity(0.34), in: RoundedRectangle(cornerRadius: 11, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 11, style: .continuous)
                            .strokeBorder(Color.white.opacity(0.10), lineWidth: 0.65)
                    )

                    Button {
                        withAnimation(reduceMotion ? nil : .spring(response: 0.26, dampingFraction: 0.86)) {
                            coordinator.isPlayerInspectorVisible = false
                        }
                        scheduleHUDAutoHide()
                    } label: {
                        Image(systemName: "xmark")
                            .font(.system(size: 11.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.82))
                            .frame(width: 36, height: 36)
                            .background(Color.black.opacity(0.30), in: Circle())
                            .overlay(Circle().strokeBorder(Color.white.opacity(0.10), lineWidth: 0.65))
                            .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                            .contentShape(Rectangle())
                    }
                    .obsidianGlassButton()
                    .help("收起面板 (Esc)")
                    .accessibilityLabel("收起控制面板")
                }

                ScrollView(.vertical, showsIndicators: true) {
                    Group {
                        switch inspectorTab {
                        case .episodes:
                            episodesDrawerTab
                        case .tracks:
                            tracksAndSubtitlesDrawerTab
                        case .qualityAndDiagnostics:
                            qualityAndDiagnosticsDrawerTab
                        }
                    }
                    .padding(.bottom, 16)
                }
                .mask(
                    LinearGradient(
                        stops: [
                            .init(color: .black, location: 0.0),
                            .init(color: .black, location: 0.94),
                            .init(color: .clear, location: 1.0),
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                )
            }
        }
    }

    private var availableTabs: [PlayerInspectorTab] {
        if coordinator.nowPlayingItem?.kind == .series {
            return PlayerInspectorTab.allCases
        }
        return [.tracks, .qualityAndDiagnostics]
    }

    private var episodesDrawerTab: some View {
        VStack(alignment: .leading, spacing: 10) {
            if let item = coordinator.nowPlayingItem {
                // Season selector directly inside the compact floating card (Circular Capsule prevents 1.5pt continuous squircle tangent artifact `[B12-P2-01]`!)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(item.sortedSeasonNumbers, id: \.self) { sNum in
                            let active = coordinator.selectedDetailSeason == sNum
                            let sTitle = item.seasonDisplayTitle(for: sNum)
                            Button {
                                coordinator.selectSeason(sNum)
                            } label: {
                                Text(sTitle)
                                    .font(.system(size: 12, weight: active ? .bold : .medium))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 12)
                                    .frame(minHeight: 34)
                                    .background(Color.white.opacity(active ? 0.22 : 0.09), in: Capsule(style: .circular))
                                    .overlay(
                                        Capsule(style: .circular).strokeBorder(
                                            active ? Color.white.opacity(0.46) : Color.white.opacity(0.12),
                                            lineWidth: active ? 1.0 : 0.6
                                        )
                                    )
                                    .higTouchTarget(minWidth: 58, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                            .fixedSize(horizontal: true, vertical: false)
                            .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                        }
                    }
                    .padding(.horizontal, 2)
                }

                let eps = item.seasons[coordinator.selectedDetailSeason] ?? []
                if coordinator.loadingSeasonNumber == coordinator.selectedDetailSeason && eps.isEmpty {
                    HStack(spacing: 8) {
                        ProgressView().tint(ObsidianPalette.textSecondary)
                        Text("正在加载分集列表…")
                            .obsidianFont(size: 12.5, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                    }
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.vertical, 20)
                } else if let seasonErr = coordinator.seasonLoadErrorBySeason[coordinator.selectedDetailSeason], eps.isEmpty {
                    VStack(spacing: 8) {
                        Text(seasonErr)
                            .obsidianFont(size: 12, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.dangerRose)
                            .multilineTextAlignment(.center)
                        Button {
                            coordinator.selectSeason(coordinator.selectedDetailSeason, forceReload: true)
                        } label: {
                            Text("重新加载分集")
                                .obsidianFont(size: 12, weight: .semibold, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 14)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(Color.white.opacity(0.14), in: Capsule())
                                .contentShape(Capsule())
                        }
                        .obsidianGlassButton()
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
                }
                LazyVStack(alignment: .leading, spacing: 8) {
                ForEach(eps) { ep in
                    let isCurrent = coordinator.nowPlayingEpisode?.id == ep.id
                    let epCached = coordinator.offlineManager.isDownloaded(
                        serverId: item.serverId,
                        itemId: item.id,
                        episodeId: ep.id,
                        profileId: coordinator.activeProfileID,
                        isKidsMode: coordinator.isKidsModeActive
                    )
                    Button {
                        Task { await coordinator.startPlayback(item: item, episode: ep) }
                    } label: {
                        HStack(spacing: 10) {
                            // 16:9 Mini Still Thumbnail with golden progress bar (`[A-P1-04]`)!
                            ZStack(alignment: .bottomLeading) {
                                FramaArtworkView(
                                    artworkSource: ep.stillArtwork ?? item.backdropArtwork,
                                    role: .backdrop,
                                    authContext: coordinator.activeAuthContext,
                                    expectedServerID: item.serverId,
                                    fallbackTitle: ep.codeLabel
                                )
                                .frame(width: 64, height: 36)

                                if ep.progressFraction > 0.01 && !ep.isPlayed {
                                    GeometryReader { g in
                                        ZStack(alignment: .leading) {
                                            Rectangle().fill(Color.black.opacity(0.75))
                                            Rectangle().fill(ObsidianPalette.accentGold).frame(width: g.size.width * ep.progressFraction)
                                        }
                                    }
                                    .frame(height: 3)
                                    .frame(maxHeight: .infinity, alignment: .bottom)
                                }
                            }
                            .frame(width: 64, height: 36)
                            .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                            .overlay(
                                RoundedRectangle(cornerRadius: 6, style: .continuous)
                                    .strokeBorder(Color.white.opacity(0.14), lineWidth: 0.7)
                            )

                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 5) {
                                    Text(ep.codeLabel)
                                        .font(.system(size: 11, weight: .bold, design: .monospaced))
                                        .foregroundStyle(isCurrent ? ObsidianPalette.accentGold : ObsidianPalette.textSecondary)
                                    if ep.isPlayed {
                                        Image(systemName: "checkmark.circle.fill")
                                            .font(.system(size: 10))
                                            .foregroundStyle(ObsidianPalette.watchedMint)
                                    }
                                    if epCached {
                                        Image(systemName: "arrow.down.circle.fill")
                                            .font(.system(size: 10))
                                            .foregroundStyle(ObsidianPalette.watchedMint)
                                    }
                                    Spacer(minLength: 2)
                                    if ep.durationSec >= 60 {
                                        Text("\(Int((ep.durationSec / 60).rounded())) 分钟")
                                            .obsidianFont(size: 10.5, maxScale: 1.15)
                                            .monospacedDigit()
                                            .foregroundStyle(ObsidianPalette.textMuted)
                                    }
                                }
                                Text(ep.title)
                                    .obsidianFont(size: 12.5, weight: isCurrent ? .bold : .medium, maxScale: 1.18)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .lineLimit(1)
                            }
                            if isCurrent {
                                Image(systemName: "waveform")
                                    .font(.system(size: 11.5, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.accentGold)
                            }
                        }
                        .padding(.horizontal, 9)
                        .padding(.vertical, 6)
                        .frame(minHeight: 48)
                        .background(
                            isCurrent ? Color.white.opacity(0.14) : Color.white.opacity(0.06),
                            in: RoundedRectangle(cornerRadius: 11, style: .continuous)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 11, style: .continuous)
                                .strokeBorder(isCurrent ? Color.white.opacity(0.36) : Color.white.opacity(0.06), lineWidth: isCurrent ? 1.0 : 0.6)
                        )
                    }
                    .obsidianRowButton(cornerRadius: 11)
                }
                }
            }
        }
    }

    private var tracksAndSubtitlesDrawerTab: some View {
        VStack(alignment: .leading, spacing: 14) {
            // Audio Tracks
            VStack(alignment: .leading, spacing: 6) {
                Text("音轨选择")
                    .font(.system(size: 12, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)

                let audios = engine.audioTracks
                if audios.isEmpty {
                    Text(coordinator.nowPlayingSource?.audioSummary ?? "原画主音轨")
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 10)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget, alignment: .leading)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                } else {
                    ForEach(audios) { track in
                        let active = engine.selectedAudioTrackID == track.mpvTrackID
                        Button {
                            engine.selectAudioTrack(track.mpvTrackID)
                        } label: {
                            HStack {
                                Text("\(track.title) · \(track.subtitleSummary)")
                                    .font(.system(size: 12.5, weight: active ? .bold : .regular))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .lineLimit(1)
                                Spacer()
                                if active {
                                    Image(systemName: "checkmark")
                                        .font(.system(size: 11, weight: .bold))
                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                }
                            }
                            .padding(.horizontal, 10)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(active ? Color.white.opacity(0.14) : Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                        }
                        .obsidianRowButton(cornerRadius: 9)
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
                    }
                }
            }

            // Subtitle Tracks + Local File Import + Online Search
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text("字幕轨道")
                        .font(.system(size: 12, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textMuted)
                    Spacer()
                    // Gate local file picker in Kids Mode so parent local & iCloud folders are never exposed (`[R11-CD-P1-04]`)!
                    if !coordinator.isKidsModeActive {
                        Button {
                            isImportingLocalSubtitle = true
                        } label: {
                            Label("本地字幕…", systemImage: "doc.badge.plus")
                                .font(.system(size: 11.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .higTouchTarget(minWidth: 72, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }

                    if coordinator.supportsOnlineSubtitleSearch && coordinator.canMutateActiveRemoteServer {
                        Button {
                            Task { await coordinator.searchOnlineSubtitles() }
                        } label: {
                            Text(coordinator.isSearchingRemoteSubtitles ? "检索中…" : "在线搜索")
                                .font(.system(size: 11.5, weight: .bold))
                                .foregroundStyle(ObsidianPalette.accentGold)
                                .higTouchTarget(minWidth: 60, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                }

                if !coordinator.supportsOnlineSubtitleSearch && !coordinator.isKidsModeActive {
                    Text("当前片源支持载入本地或拖入 .ass / .srt 外挂字幕")
                        .font(.system(size: 11))
                        .foregroundStyle(ObsidianPalette.textMuted)
                }

                Button {
                    engine.selectSubtitleTrack(0)
                } label: {
                    HStack {
                        Text("关闭字幕")
                            .font(.system(size: 12.5, weight: engine.selectedSubtitleTrackID == 0 ? .bold : .regular))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        if engine.selectedSubtitleTrackID == 0 {
                            Image(systemName: "checkmark")
                                .font(.system(size: 11, weight: .bold))
                                .foregroundStyle(ObsidianPalette.watchedMint)
                        }
                    }
                    .padding(.horizontal, 10)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(engine.selectedSubtitleTrackID == 0 ? Color.white.opacity(0.14) : Color.white.opacity(0.05), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                }
                .obsidianRowButton(cornerRadius: 9)
                .accessibilityAddTraits(engine.selectedSubtitleTrackID == 0 ? [.isButton, .isSelected] : .isButton)

                ForEach(engine.subtitleTracks) { sub in
                    let active = engine.selectedSubtitleTrackID == sub.mpvTrackID
                    Button {
                        engine.selectSubtitleTrack(sub.mpvTrackID)
                    } label: {
                        HStack {
                            Text("\(sub.title) · \(sub.subtitleSummary)")
                                .font(.system(size: 12.5, weight: active ? .bold : .regular))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .lineLimit(1)
                            Spacer()
                            if active {
                                Image(systemName: "checkmark")
                                    .font(.system(size: 11, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.watchedMint)
                            }
                        }
                        .padding(.horizontal, 10)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(active ? Color.white.opacity(0.14) : Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                    }
                    .obsidianRowButton(cornerRadius: 9)
                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
                }

                ForEach(coordinator.remoteSubtitleCandidates, id: \.id) { cand in
                    Button {
                        Task { await coordinator.downloadAndMountRemoteSubtitle(cand) }
                    } label: {
                        HStack {
                            Image(systemName: "icloud.and.arrow.down")
                                .font(.system(size: 12))
                                .foregroundStyle(ObsidianPalette.watchedMint)
                            Text(cand.name)
                                .font(.system(size: 12))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .lineLimit(1)
                            Spacer()
                        }
                        .padding(.horizontal, 10)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(Color.white.opacity(0.10), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                    }
                    .obsidianRowButton(cornerRadius: 9)
                }
            }

            // Subtitle Scale Slider (60% ~ 180%) + Dark Backdrop Box + Sync Offsets (Unified ObsidianSettingsSlider `[B-P3-03]`!)
            VStack(alignment: .leading, spacing: 8) {
                Text("字幕样式与时间轴校准")
                    .obsidianFont(size: 12, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textMuted)

                Toggle("字幕暗透底框（强高光增强）", isOn: $coordinator.isSubtitleBackdropBoxEnabled)
                    .obsidianFont(size: 12.5, weight: .medium, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .toggleStyle(ObsidianSwitchToggleStyle())

                #if os(macOS)
                let compactSubtitleLabel = "迷你小窗仅显示主字幕"
                #else
                let compactSubtitleLabel = "竖屏小窗仅显示主字幕"
                #endif
                Toggle(compactSubtitleLabel, isOn: $coordinator.compactStageMainSubtitleOnly)
                    .obsidianFont(size: 12.5, weight: .medium, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .toggleStyle(ObsidianSwitchToggleStyle())

                HStack(spacing: 8) {
                    Text("字号 \(Int((engine.subtitleScale * 100).rounded()))%")
                        .obsidianFont(size: 12, maxScale: 1.18)
                        .monospacedDigit()
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(width: 76, alignment: .leading)
                    ObsidianSettingsSlider(
                        value: Binding(
                            get: { engine.subtitleScale },
                            set: { coordinator.updateSubtitleScalePreference($0) }
                        ),
                        in: 0.6...1.8,
                        step: 0.05,
                        defaultValue: 1.0,
                        accessibilityTitle: "字幕字号缩放"
                    )
                    .tint(.white)
                    .accessibilityLabel("字幕字号缩放")
                    .accessibilityValue("\(Int((engine.subtitleScale * 100).rounded()))%")
                }

                if engine.isSelectedSubtitleExternalOrOverlay {
                    VStack(alignment: .leading, spacing: 4) {
                        HStack(spacing: 6) {
                            Text(String(format: "字幕时间轴 %+.1fs", engine.subtitleDelaySec))
                                .font(.system(size: 12))
                                .monospacedDigit()
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .lineLimit(1)
                            Spacer()
                            if abs(engine.subtitleDelaySec) >= 0.05 {
                                Button {
                                    engine.setSubtitleDelay(seconds: 0)
                                } label: {
                                    Text("归零")
                                        .font(.system(size: 11, weight: .bold))
                                        .foregroundStyle(ObsidianPalette.accentGold)
                                        .padding(.horizontal, 9)
                                        .frame(minHeight: 30)
                                        .background(Color.white.opacity(0.10), in: Capsule())
                                        .higTouchTarget(minWidth: 46, minHeight: ObsidianMetrics.minTouchTarget)
                                }
                                .obsidianGlassButton()
                            }
                        }
                        HStack(spacing: 6) {
                            offsetPill("-0.1s") { engine.setSubtitleDelay(seconds: engine.subtitleDelaySec - 0.1) }
                            offsetPill("+0.1s") { engine.setSubtitleDelay(seconds: engine.subtitleDelaySec + 0.1) }
                            Spacer()
                        }
                    }
                } else {
                    Text("内封流字幕（外挂字幕支持时间轴微调）")
                        .font(.system(size: 11.5))
                        .foregroundStyle(ObsidianPalette.textMuted)
                }

                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 6) {
                        Text("音频同步 \(engine.audioDelayMs)ms")
                            .obsidianFont(size: 12, maxScale: 1.18)
                            .monospacedDigit()
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .lineLimit(1)
                        Spacer()
                        if engine.audioDelayMs != 0 {
                            Button {
                                engine.setAudioDelay(milliseconds: 0)
                            } label: {
                                Text("归零")
                                    .obsidianFont(size: 11, weight: .bold, maxScale: 1.15)
                                    .foregroundStyle(ObsidianPalette.accentGold)
                                    .padding(.horizontal, 9)
                                    .frame(minHeight: 30)
                                    .background(Color.white.opacity(0.10), in: Capsule())
                                    .higTouchTarget(minWidth: 46, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                        }
                    }
                    HStack(spacing: 6) {
                        offsetPill("-50ms") { engine.setAudioDelay(milliseconds: engine.audioDelayMs - 50) }
                        offsetPill("+50ms") { engine.setAudioDelay(milliseconds: engine.audioDelayMs + 50) }
                        Spacer()
                    }
                }
            }
        }
    }

    private func offsetPill(_ label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label)
                .obsidianFont(size: 11.5, weight: .bold, design: .monospaced, maxScale: 1.15)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .padding(.horizontal, 11)
                .frame(minHeight: 34)
                .background(Color.white.opacity(0.10), in: Capsule())
                .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)
        }
        .obsidianGlassButton()
    }

    @ViewBuilder
    private var drawerSpeedGridSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("播放倍速")
                .obsidianFont(size: 12, weight: .bold, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textMuted)
            if isMobileLandscapeStyle {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                            let active = abs(engine.playbackSpeed - spd) < 0.01
                            Button {
                                engine.setSpeed(spd)
                            } label: {
                                Text(Self.formatPlaybackSpeed(spd))
                                    .obsidianFont(size: 11.5, weight: active ? .bold : .medium, design: .monospaced, maxScale: 1.15)
                                    .lineLimit(1)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 12)
                                    .frame(minHeight: 34)
                                    .background(Color.white.opacity(active ? 0.20 : 0.08), in: Capsule())
                                    .overlay(
                                        Capsule().strokeBorder(
                                            active ? Color.white.opacity(0.46) : Color.clear,
                                            lineWidth: 0.9
                                        )
                                    )
                                    .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                            .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
                        }
                    }
                }
            } else {
                let speedCols = Array(repeating: GridItem(.flexible(), spacing: 5), count: 4)
                LazyVGrid(columns: speedCols, spacing: 5) {
                    ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                        let active = abs(engine.playbackSpeed - spd) < 0.01
                        Button {
                            engine.setSpeed(spd)
                        } label: {
                            Text(Self.formatPlaybackSpeed(spd))
                                .obsidianFont(size: 11.5, weight: active ? .bold : .medium, design: .monospaced, maxScale: 1.15)
                                .lineLimit(1)
                                .minimumScaleFactor(0.82)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(maxWidth: .infinity)
                                .frame(minHeight: 34)
                                .background(Color.white.opacity(active ? 0.20 : 0.08), in: Capsule())
                                .overlay(
                                    Capsule().strokeBorder(
                                        active ? Color.white.opacity(0.46) : Color.clear,
                                        lineWidth: 0.9
                                    )
                                )
                                .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var drawerAspectRatioSection: some View {
        #if os(macOS)
        Text("HDR 色彩与画面比例")
            .font(.system(size: 12, weight: .bold))
            .foregroundStyle(ObsidianPalette.textMuted)

        ForEach(FramaToneMappingMode.allCases) { mode in
            let active = engine.toneMappingMode == mode
            Button {
                coordinator.updateToneMappingPreference(mode)
            } label: {
                HStack {
                    Text(mode.title)
                        .font(.system(size: 12, weight: active ? .bold : .regular))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                    Spacer()
                    if active {
                        Image(systemName: "checkmark")
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(ObsidianPalette.watchedMint)
                    }
                }
                .padding(.horizontal, 10)
                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                .background(active ? Color.white.opacity(0.14) : Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
            }
            .obsidianRowButton(cornerRadius: 9)
            .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
        }
        #else
        Text("画面比例")
            .font(.system(size: 12, weight: .bold))
            .foregroundStyle(ObsidianPalette.textMuted)
        #endif

        HStack(spacing: 6) {
            ForEach(FramaAspectMode.allCases) { aspect in
                let active = engine.aspectMode == aspect
                Button {
                    coordinator.updateAspectModePreference(aspect)
                } label: {
                    Text(aspect.label)
                        .font(.system(size: 11.5, weight: active ? .bold : .medium))
                        .lineLimit(1)
                        .minimumScaleFactor(0.78)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(maxWidth: .infinity)
                        .frame(minHeight: 36)
                        .background(Color.white.opacity(active ? 0.20 : 0.08), in: Capsule(style: .circular))
                        .overlay(
                            Capsule(style: .circular).strokeBorder(
                                active ? Color.white.opacity(0.46) : Color.clear,
                                lineWidth: 0.9
                            )
                        )
                        .contentShape(Capsule())
                }
                .obsidianGlassButton()
                .frame(maxWidth: .infinity, minHeight: ObsidianMetrics.minTouchTarget)
                .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
            }
        }
    }

    @ViewBuilder
    private var drawerSleepTimerSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text("睡眠定时")
                    .font(.system(size: 12, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)
                Spacer()
                if let remain = coordinator.sleepTimerRemainingSec {
                    Text("剩余 \(Self.formatTimecode(Double(remain)))")
                        .font(.system(size: 11.5, weight: .semibold))
                        .monospacedDigit()
                        .foregroundStyle(ObsidianPalette.watchedMint)
                }
            }
            HStack(spacing: 5) {
                ForEach(SleepTimerPreset.allCases) { preset in
                    let active = coordinator.sleepTimerPreset == preset
                    Button {
                        coordinator.sleepTimerPreset = preset
                    } label: {
                        Text(preset.compactChipTitle(for: coordinator.nowPlayingItem?.kind))
                            .font(.system(size: 11.5, weight: active ? .bold : .medium))
                            .lineLimit(1)
                            .minimumScaleFactor(0.80)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(maxWidth: .infinity)
                            .frame(minHeight: 36)
                            .background(Color.white.opacity(active ? 0.20 : 0.08), in: Capsule())
                            .overlay(
                                Capsule().strokeBorder(
                                    active ? Color.white.opacity(0.46) : Color.clear,
                                    lineWidth: 0.9
                                )
                            )
                            .contentShape(Capsule())
                    }
                    .obsidianGlassButton()
                    .frame(maxWidth: .infinity, minHeight: ObsidianMetrics.minTouchTarget)
                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                }
            }
        }
    }

    private var qualityAndDiagnosticsDrawerTab: some View {
        VStack(alignment: .leading, spacing: 12) {
            if isMobileLandscapeStyle {
                drawerAspectRatioSection
                drawerSleepTimerSection
            } else {
                drawerSpeedGridSection
            }

            // Background Audio-Only Drama Switch (Available Across iPhone Landscape, iPad & macOS — syncs PiP guard!)
            Toggle(
                "后台省电听剧（关闭画面仅播声音）",
                isOn: Binding(
                    get: { engine.isAudioOnlyBackground },
                    set: { enabled in
                        coordinator.setAudioOnlyBackgroundDramaMode(enabled)
                    }
                )
            )
            .font(.system(size: 12, weight: .medium))
            .foregroundStyle(ObsidianPalette.textPrimary)
            .toggleStyle(ObsidianSwitchToggleStyle())

            // One-tap Favorite & Cache actions in mobile landscape drawer (`[R11-A-P2-03]`)
            if isMobileLandscapeStyle, let item = coordinator.nowPlayingItem {
                let targetEp = coordinator.nowPlayingEpisode
                let isCached = coordinator.offlineManager.isDownloaded(
                    serverId: item.serverId,
                    itemId: item.id,
                    episodeId: targetEp?.id,
                    profileId: coordinator.activeProfileID,
                    isKidsMode: coordinator.isKidsModeActive
                )
                HStack(spacing: 8) {
                    Button {
                        coordinator.toggleFavorite(itemID: item.id)
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: item.isFavorite ? "heart.fill" : "heart")
                                .font(.system(size: 12.5, weight: .semibold))
                                .foregroundStyle(item.isFavorite ? ObsidianPalette.favoriteRose : ObsidianPalette.textPrimary)
                            Text(item.isFavorite ? "已收藏" : "收藏")
                                .obsidianFont(size: 12, weight: .semibold, maxScale: 1.15)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                        }
                        .frame(maxWidth: .infinity)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(Color.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }
                    .obsidianRowButton(cornerRadius: 10)

                    Button {
                        if isCached {
                            coordinator.presentToast("当前内容已缓存至本机")
                        } else {
                            coordinator.downloadToOfflineCache(item: item, episode: targetEp)
                        }
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: isCached ? "checkmark.circle.fill" : "arrow.down.circle")
                                .font(.system(size: 12.5, weight: .semibold))
                                .foregroundStyle(isCached ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                            Text(isCached ? "已缓存" : (targetEp != nil ? "缓存本集" : "离线缓存"))
                                .obsidianFont(size: 12, weight: .semibold, maxScale: 1.15)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                        }
                        .frame(maxWidth: .infinity)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(Color.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }
                    .obsidianRowButton(cornerRadius: 10)
                }
            }

            // Source switching
            if let item = coordinator.nowPlayingItem, item.sources.count > 1 {
                Text("切换清晰度版本")
                    .font(.system(size: 12, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)
                ForEach(item.sources) { src in
                    let active = coordinator.nowPlayingSource?.id == src.id
                    Button {
                        Task { await coordinator.switchMediaSourceDuringPlayback(src) }
                    } label: {
                        HStack {
                            Text(src.label)
                                .font(.system(size: 12, weight: active ? .bold : .regular))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .lineLimit(1)
                            Spacer()
                            if active {
                                Image(systemName: "checkmark")
                                    .font(.system(size: 11, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.watchedMint)
                            }
                        }
                        .padding(.horizontal, 10)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(active ? Color.white.opacity(0.14) : Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                    }
                    .obsidianRowButton(cornerRadius: 9)
                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                }
            }

            if isMobileLandscapeStyle {
                drawerSpeedGridSection
            } else {
                drawerAspectRatioSection
                drawerSleepTimerSection
            }

            // Embedded MKV / Media Chapters Jump List (>= 44pt touch target, `[C9-P1-06]`)
            if !engine.chapters.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    Text("影片章节（\(engine.chapters.count)）")
                        .obsidianFont(size: 12, weight: .bold, maxScale: 1.15)
                        .foregroundStyle(ObsidianPalette.textMuted)
                    ForEach(engine.chapters) { chapter in
                        Button {
                            engine.seek(to: chapter.timeSec, userInitiated: true)
                        } label: {
                            HStack {
                                Text(chapter.title)
                                    .obsidianFont(size: 12, weight: .medium, maxScale: 1.15)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .lineLimit(1)
                                Spacer()
                                Text(Self.formatTimecode(chapter.timeSec))
                                    .font(.system(size: 11.5, design: .monospaced))
                                    .foregroundStyle(ObsidianPalette.textSecondary)
                            }
                            .padding(.horizontal, 10)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                        }
                        .obsidianRowButton()
                    }
                }
            }

            // Custom Per-Series Intro / Credits Skip Duration Calibration (Clean Two-Row Subgroups — Never Overflows 304pt Drawer, `[A9-P1-05]`)!
            if coordinator.nowPlayingItem?.kind == .series {
                let currentIntroEnd = Int((coordinator.nowPlayingEpisode?.introEndSec ?? coordinator.nowPlayingItem?.introEndSec ?? 0).rounded())
                let explicitCreditsStart = coordinator.nowPlayingEpisode?.creditsStartSec ?? coordinator.nowPlayingItem?.creditsStartSec
                let explicitOutroDur: Int? = explicitCreditsStart.map { max(0, Int((effectiveDuration - $0).rounded())) }
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        Text("片头 / 片尾跳过（本剧记忆）")
                            .obsidianFont(size: 12, weight: .bold, maxScale: 1.15)
                            .foregroundStyle(ObsidianPalette.textMuted)
                        Spacer()
                        Button {
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: 0, outroDurationSec: 0) }
                        } label: {
                            Text("关闭跳过")
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textSecondary)
                                .higTouchTarget(minWidth: 58, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text(currentIntroEnd > 0 ? "片头跳过：\(currentIntroEnd)s" : "片头跳过：未设置")
                                .font(.system(size: 11.5, weight: .medium))
                                .monospacedDigit()
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Spacer()
                            Button {
                                let mark = max(5, min(360, engine.currentTimeSec.rounded()))
                                Task { await coordinator.updateCustomSkipDurations(introEndSec: mark, outroDurationSec: explicitOutroDur.map(Double.init)) }
                            } label: {
                                Text("设为当前时间")
                                    .font(.system(size: 11, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.accentGold)
                                    .padding(.horizontal, 10)
                                    .frame(minHeight: 32)
                                    .background(Color.white.opacity(0.10), in: Capsule())
                                    .higTouchTarget(minWidth: 78, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                        }
                        HStack(spacing: 6) {
                            if currentIntroEnd >= 15 {
                                offsetPill("-15s") {
                                    let nextIntro = Double(max(0, currentIntroEnd - 15))
                                    Task { await coordinator.updateCustomSkipDurations(introEndSec: nextIntro, outroDurationSec: explicitOutroDur.map(Double.init)) }
                                }
                            }
                            offsetPill("+15s") {
                                let nextIntro = Double(min(360, max(15, currentIntroEnd + 15)))
                                Task { await coordinator.updateCustomSkipDurations(introEndSec: nextIntro, outroDurationSec: explicitOutroDur.map(Double.init)) }
                            }
                            Spacer()
                        }
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text(explicitOutroDur.map { $0 > 0 ? "片尾跳过：\($0)s" : "片尾跳过：已关闭" } ?? "片尾跳过：未设置")
                                .font(.system(size: 11.5, weight: .medium))
                                .monospacedDigit()
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Spacer()
                            Button {
                                let remain = max(15, min(360, (effectiveDuration - engine.currentTimeSec).rounded()))
                                let introVal = currentIntroEnd > 0 ? Double(currentIntroEnd) : nil
                                Task { await coordinator.updateCustomSkipDurations(introEndSec: introVal, outroDurationSec: remain) }
                            } label: {
                                Text("设为当前剩余")
                                    .font(.system(size: 11, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.accentGold)
                                    .padding(.horizontal, 10)
                                    .frame(minHeight: 32)
                                    .background(Color.white.opacity(0.10), in: Capsule())
                                    .higTouchTarget(minWidth: 78, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                        }
                        HStack(spacing: 6) {
                            ForEach([60, 90, 120], id: \.self) { sec in
                                let selected = explicitOutroDur.map { abs($0 - sec) <= 5 } ?? false
                                Button {
                                    let introVal = currentIntroEnd > 0 ? Double(currentIntroEnd) : nil
                                    Task { await coordinator.updateCustomSkipDurations(introEndSec: introVal, outroDurationSec: Double(sec)) }
                                } label: {
                                    Text("\(sec)s")
                                        .font(.system(size: 11, weight: selected ? .bold : .medium, design: .monospaced))
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .padding(.horizontal, 10)
                                        .frame(minHeight: 32)
                                        .background(Color.white.opacity(selected ? 0.22 : 0.08), in: Capsule())
                                        .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                                }
                                .obsidianGlassButton()
                                .accessibilityAddTraits(selected ? [.isButton, .isSelected] : [.isButton])
                            }
                            Spacer()
                        }
                    }
                }
            }

            // Pro Display XDR 2×2 Real-Time Telemetry Cards (DESIGN_SYSTEM.md §2.4 `[B-P2-05]`)
            let diag = engine.diagnostics
            let hwLower = diag.hardwareDecoder.lowercased()
            let friendlyHW: String = {
                if hwLower.isEmpty || hwLower.contains("videotoolbox") {
                    return "Apple 硬件解码"
                }
                if hwLower == "no" || hwLower == "none" {
                    return "CPU 软解回退"
                }
                return diag.hardwareDecoder
            }()
            let specSummary = diag.videoWidth > 0
                ? "\(diag.videoWidth)×\(diag.videoHeight) · \(diag.videoCodec.uppercased())"
                : (coordinator.nowPlayingSource?.resolutionBadge ?? "准备中")
            let edrSummary = !diag.transferGamma.isEmpty
                ? "\(diag.transferGamma.uppercased()) · \(diag.estimatedPeakNits) nits"
                : (coordinator.nowPlayingSource?.dynamicRangeBadge ?? "标准动态范围")
            let fpsSummary = diag.renderedFPS > 0
                ? String(format: "%.2f fps · 丢 %lld 帧", diag.renderedFPS, diag.droppedFrames)
                : "等待首帧渲染"

            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text("音画规格与统计")
                        .obsidianFont(size: 12, weight: .bold, maxScale: 1.18)
                        .foregroundStyle(ObsidianPalette.textSecondary)
                    Spacer()
                    let dynamicBadgeLabel = diag.estimatedPeakNits >= 800
                        ? "EDR 扩展动态"
                        : (diag.videoWidth > 0 ? "SDR 标准动态" : "准备中")
                    Text(dynamicBadgeLabel)
                        .font(.system(size: 10, weight: .bold))
                        .monospacedDigit()
                        .foregroundStyle(diag.estimatedPeakNits >= 800 ? ObsidianPalette.accentGold : ObsidianPalette.textSecondary)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Color.white.opacity(0.08), in: Capsule())
                }

                let telemetryCols = [
                    GridItem(.flexible(), spacing: 7),
                    GridItem(.flexible(), spacing: 7),
                ]
                LazyVGrid(columns: telemetryCols, spacing: 7) {
                    telemetryMetricTile(label: "分辨率 / 编码", value: specSummary)
                    telemetryMetricTile(label: "动态范围 / 峰值", value: edrSummary)
                    telemetryMetricTile(label: "解码管线", value: friendlyHW)
                    telemetryMetricTile(label: "实时帧率", value: fpsSummary)
                }
            }
            .padding(10)
            .background(Color.black.opacity(0.32), in: RoundedRectangle(cornerRadius: 11, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 11, style: .continuous)
                    .strokeBorder(Color.white.opacity(0.08), lineWidth: 0.7)
            )
        }
    }

    private func telemetryMetricTile(label: String, value: String) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(label)
                .font(.system(size: 10, weight: .medium))
                .foregroundStyle(ObsidianPalette.textMuted)
                .lineLimit(1)
            Text(value)
                .font(.system(size: 11, weight: .semibold))
                .monospacedDigit()
                .foregroundStyle(ObsidianPalette.textPrimary)
                .lineLimit(1)
                .minimumScaleFactor(0.85)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 8)
        .padding(.vertical, 7)
        .background(Color.white.opacity(0.05), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
    }

    // MARK: - Touch / Click / Scroll-Wheel / Context-Menu Gestures (Cancellation-Safe `@GestureState` + Edge Safe Zones!)

    private func isPointInsideGestureSafeZone(_ pt: CGPoint, in size: CGSize, isCompactInline16x9: Bool) -> Bool {
        if isCompactInline16x9 {
            return pt.x > 16 && pt.x < size.width - 16 && pt.y > 14 && pt.y < size.height - 20
        }
        if isMobileLandscapeStyle {
            // Exclude iOS top Notification Center (`36pt`), bottom Home Indicator (`28pt`), and side edge-back (`24pt`)!
            return pt.x > 24 && pt.x < size.width - 24 && pt.y > 36 && pt.y < size.height - 28
        }
        return true
    }

    private func gestureSurface(in size: CGSize, isCompactInline16x9: Bool = false) -> some View {
        let allowsHorizontalSwipeSeek = isMobileLandscapeStyle || isCompactInline16x9
        // Zero-latency center tap zone on iOS/iPadOS (`[R11-A-P1-02]`):
        // Center 34% binds ONLY a single-tap recognizer (0ms HUD toggle, ZERO 300ms double-tap timeout!),
        // while left/right 33% zones support rapid double-tap ±10s seek plus single-tap fallback!
        let handleSingleTap: () -> Void = {
            #if os(macOS)
            NSApp.keyWindow?.makeFirstResponder(nil)
            #endif
            coordinator.clearAllInteractiveControlFocus()
            if Date().timeIntervalSince(lastTemporaryHoldEndedAt) < 0.15 {
                return
            }
            if coordinator.isPlayerTouchLocked {
                withAnimation(reduceMotion ? nil : .easeOut(duration: 0.18)) {
                    lockBadgeVisible = true
                }
                scheduleLockBadgeAutoHide()
                return
            }
            if coordinator.isPlayerInspectorVisible {
                withAnimation(reduceMotion ? nil : .spring(response: 0.26, dampingFraction: 0.86)) {
                    coordinator.isPlayerInspectorVisible = false
                }
            } else {
                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) {
                    coordinator.isPlayerPureCleanMode.toggle()
                }
            }
            scheduleHUDAutoHide()
        }
        let handleSideDoubleTap: (Bool) -> Void = { isBackward in
            guard !coordinator.isPlayerTouchLocked else { return }
            let now = Date()
            let isRapidChain = now.timeIntervalSince(lastDoubleTapAt) < 0.75
            lastDoubleTapAt = now
            if isBackward {
                doubleTapAccumulatedSec = (isRapidChain && doubleTapAccumulatedSec < 0) ? (doubleTapAccumulatedSec - 10) : -10
                engine.seekRelative(by: -10)
                flashGestureHUD(.seekBackward, "快退 \(abs(doubleTapAccumulatedSec)) 秒")
            } else {
                doubleTapAccumulatedSec = (isRapidChain && doubleTapAccumulatedSec > 0) ? (doubleTapAccumulatedSec + 10) : 10
                engine.seekRelative(by: 10)
                flashGestureHUD(.seekForward, "快进 \(doubleTapAccumulatedSec) 秒")
            }
            scheduleHUDAutoHide()
        }

        return Group {
            if isMobileLandscapeStyle || isCompactInline16x9 {
                HStack(spacing: 0) {
                    Color.clear
                        .contentShape(Rectangle())
                        .frame(width: size.width * 0.33)
                        .onTapGesture(count: 2) { handleSideDoubleTap(true) }
                        .onTapGesture(count: 1) { handleSingleTap() }

                    Color.clear
                        .contentShape(Rectangle())
                        .frame(maxWidth: .infinity)
                        .onTapGesture(count: 1) { handleSingleTap() }

                    Color.clear
                        .contentShape(Rectangle())
                        .frame(width: size.width * 0.33)
                        .onTapGesture(count: 2) { handleSideDoubleTap(false) }
                        .onTapGesture(count: 1) { handleSingleTap() }
                }
            } else {
                Color.clear
                    .contentShape(Rectangle())
                    #if os(macOS)
                    .onTapGesture(count: 2) {
                        guard !coordinator.isPlayerTouchLocked else { return }
                        coordinator.prepareEnterFullscreenFromMiniWindow()
                        onToggleFullscreen?()
                    }
                    #endif
                    .onTapGesture(count: 1) { handleSingleTap() }
            }
        }
            #if os(macOS)
            .background(
                MacPlayerScrollWheelCatcher(
                    excludeTrailingInspectorWidth: coordinator.isPlayerInspectorVisible ? (ObsidianMetrics.desktopInspectorWidth + 32) : 0,
                    isBlockedByModal: coordinator.hasAnyModalPresented,
                    isScrubbing: isScrubbing,
                    allowCanvasWindowDrag: !isMobileLandscapeStyle && !isCompactInline16x9 && (size.width < 660 || size.height < 380),
                    onVerticalScroll: { deltaY in
                        guard !coordinator.isPlayerTouchLocked else { return }
                        let step = max(-8.0, min(8.0, Double(deltaY) * 1.4))
                        guard abs(step) >= 0.4 else { return }
                        let nextVol = min(100.0, max(0.0, engine.volumePercent + step))
                        engine.setVolume(nextVol)
                        flashGestureHUD(.volume, "音量 \(Int(nextVol.rounded()))%", progress: nextVol / 100.0)
                    },
                    onHorizontalScrub: { deltaSeconds, isCommit in
                        // Enable macOS trackpad two-finger horizontal scrub seek directly (`[MAC-P1-03]`)!
                        guard !coordinator.isPlayerTouchLocked else { return }
                        if !isScrubbing {
                            dragStartTimeSec = engine.currentTimeSec
                            isScrubbing = true
                        }
                        let target = min(effectiveDuration, max(0.0, dragStartTimeSec + deltaSeconds))
                        scrubPreviewSec = target
                        let kind: GestureHUDKind = deltaSeconds >= 0 ? .seekForward : .seekBackward
                        let sign = deltaSeconds >= 0 ? "+" : ""
                        flashGestureHUD(kind, "\(Self.formatTimecode(target)) (\(sign)\(Int(deltaSeconds.rounded()))s)")
                        if isCommit {
                            isScrubbing = false
                            engine.seek(to: target, userInitiated: true)
                            scheduleHUDAutoHide()
                        }
                    }
                )
            )
            .contextMenu {
                if !coordinator.isPlayerTouchLocked {
                    Button(engine.state.isActivePlaying ? "暂停" : "播放") {
                        _ = coordinator.handleSingleKeyShortcut("space")
                    }
                    Button("快退 10 秒") { _ = coordinator.handleSingleKeyShortcut("left") }
                    Button("快进 10 秒") { _ = coordinator.handleSingleKeyShortcut("right") }
                    Divider()
                    Button("切换音轨") { _ = coordinator.handleSingleKeyShortcut("a") }
                    Button("切换字幕") { _ = coordinator.handleSingleKeyShortcut("s") }
                    if !coordinator.isKidsModeActive {
                        Button("加载本地外挂字幕…") { isImportingLocalSubtitle = true }
                    }
                    Menu("播放倍速") {
                        ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                            Button {
                                engine.setSpeed(spd)
                            } label: {
                                if abs(engine.playbackSpeed - spd) < 0.01 {
                                    Label("\(Self.formatPlaybackSpeed(spd)) 倍速", systemImage: "checkmark")
                                } else {
                                    Text("\(Self.formatPlaybackSpeed(spd)) 倍速")
                                }
                            }
                        }
                    }
                    Menu("画面比例") {
                        ForEach(FramaAspectMode.allCases) { mode in
                            Button {
                                coordinator.updateAspectModePreference(mode)
                            } label: {
                                if engine.aspectMode == mode {
                                    Label(mode.label, systemImage: "checkmark")
                                } else {
                                    Text(mode.label)
                                }
                            }
                        }
                    }
                    Divider()
                    if !coordinator.isMiniPlayerModeEnabled && !coordinator.isCompactMacPlayerWindow {
                        Button(coordinator.isPlayerInspectorVisible ? "收起检查器" : "显示检查器") {
                            coordinator.isPlayerInspectorVisible.toggle()
                        }
                    }
                    Button(coordinator.isPlayerPureCleanMode ? "显示播放控制栏" : "纯享模式") {
                        _ = coordinator.handleSingleKeyShortcut("h")
                    }
                    Button(coordinator.isFloatOnTopEnabled ? "取消窗口置顶" : "保持窗口置顶") {
                        coordinator.toggleFloatOnTopWithHUD()
                    }
                    Button((coordinator.isMiniPlayerModeEnabled || coordinator.isCompactMacPlayerWindow) ? "还原标准播放窗口" : "切换迷你悬浮小窗") {
                        coordinator.toggleMiniPlayerMode()
                    }
                    Button("保存无损画面截帧") {
                        Task { await coordinator.captureCurrentFrameWithFeedback() }
                    }
                }
            }
            #endif
            .simultaneousGesture(
                MagnificationGesture()
                    .onChanged { scale in
                        guard (isMobileLandscapeStyle || isCompactInline16x9),
                              !coordinator.isPlayerTouchLocked,
                              !coordinator.isPlayerInspectorVisible
                        else { return }
                        if !isPinchingActive {
                            isPinchingActive = true
                            hold2xTriggerTask?.cancel()
                            hold2xTriggerTask = nil
                            if engine.isTemporaryHold2x {
                                engine.endTemporarySpeedHold()
                            }
                            if isScrubbing {
                                isScrubbing = false
                            }
                            activeGestureAxis = nil
                        }
                        guard !pinchTriggeredInSession else { return }
                        if scale > 1.15 && engine.aspectMode != .fill {
                            pinchTriggeredInSession = true
                            coordinator.updateAspectModePreference(.fill)
                            coordinator.emitTransientPlayerHUD(systemImage: "arrow.up.left.and.arrow.down.right", text: "画面比例：裁切铺满")
                        } else if scale < 0.86 && engine.aspectMode != .fit {
                            pinchTriggeredInSession = true
                            coordinator.updateAspectModePreference(.fit)
                            coordinator.emitTransientPlayerHUD(systemImage: "aspectratio", text: "画面比例：原始适应")
                        }
                    }
                    .onEnded { _ in
                        pinchTriggeredInSession = false
                        isPinchingActive = false
                    }
            )
            // Unified `@GestureState`-tracked press + drag recognizer:
            // - Evaluates safe-zone ONCE on the first event of every drag session (no `dist < 4` cap that drops fast ProMotion swipes `[A-P1-03]`!)
            // - Always refreshes `UIScreen.main.brightness` at drag start so Control Center edits never cause flash jumps!
            // - Mutually exclusive with two-finger pinch (`isPinchingActive`)!
            // - Supports upward swipe on 16:9 portrait companion stage to enter fullscreen fluidly (`[A-P3-03]`)!
            .simultaneousGesture(
                DragGesture(minimumDistance: 0)
                    .updating($isSurfacePressOrDragLive) { _, state, _ in
                        state = true
                    }
                    .onChanged { drag in
                        guard !coordinator.isPlayerTouchLocked,
                              !coordinator.isPlayerInspectorVisible,
                              !isPinchingActive
                        else {
                            if isScrubbing { isScrubbing = false }
                            if engine.isTemporaryHold2x { engine.endTemporarySpeedHold() }
                            return
                        }
                        let dist = hypot(drag.translation.width, drag.translation.height)
                        if !dragSessionEvaluated {
                            dragSessionEvaluated = true
                            guard isPointInsideGestureSafeZone(drag.startLocation, in: size, isCompactInline16x9: isCompactInline16x9) else {
                                dragStartedInSafeZone = false
                                return
                            }
                            dragStartedInSafeZone = true
                            let isMiniFloatCanvas = !isMobileLandscapeStyle && !isCompactInline16x9 && (size.width < 660 || size.height < 380)
                            if !isScrubbing && !isMiniFloatCanvas && dist < 10 {
                                hold2xTriggerTask = Task { @MainActor in
                                    // 480ms threshold matches iOS UILongPressGestureRecognizer default to prevent accidental 2x on slow HUD taps (`[UX-11]`)
                                    try? await Task.sleep(nanoseconds: 480_000_000)
                                    guard !Task.isCancelled,
                                          !coordinator.isPlayerTouchLocked,
                                          !coordinator.isPlayerInspectorVisible,
                                          !isPinchingActive,
                                          activeGestureAxis == nil,
                                          !isScrubbing
                                    else { return }
                                    #if os(iOS)
                                    UIImpactFeedbackGenerator(style: .light).impactOccurred()
                                    #endif
                                    engine.beginTemporarySpeedHold(2.0)
                                }
                            }
                        }

                        guard dragStartedInSafeZone else { return }

                        if dist > 10 {
                            hold2xTriggerTask?.cancel()
                            hold2xTriggerTask = nil
                        }
                        // Smooth handoff: if user entered 2.0x hold and then slides horizontally > 26pt, cancel 2.0x and enter Seek!
                        if engine.isTemporaryHold2x {
                            if allowsHorizontalSwipeSeek && abs(drag.translation.width) > 26 && abs(drag.translation.width) > abs(drag.translation.height) * 1.2 {
                                engine.endTemporarySpeedHold()
                            } else {
                                return
                            }
                        }

                        guard allowsHorizontalSwipeSeek else { return }
                        if activeGestureAxis == nil && dist >= 14 {
                            if abs(drag.translation.width) > abs(drag.translation.height) * 1.15 {
                                dragStartTimeSec = engine.currentTimeSec
                                activeGestureAxis = .horizontalSeek
                                isScrubbing = true
                                hudAutoHideTask?.cancel()
                            } else if isMobileLandscapeStyle {
                                // Downward swipe in the middle band on iPhone landscape fullscreen exits back to Portrait Companion (`[R11-A-P1-02]`)!
                                let isCenterSwipeDown = (size.height < 520)
                                    && onToggleFullscreen != nil
                                    && drag.startLocation.x >= size.width * 0.30
                                    && drag.startLocation.x <= size.width * 0.70
                                    && drag.translation.height > 56
                                if isCenterSwipeDown {
                                    dragStartedInSafeZone = false
                                    onToggleFullscreen?()
                                    return
                                }
                                // Only read system volume & screen brightness once committed to vertical adjust (`[A7-P3-3]`)!
                                engine.syncHardwareVolumeFromSystemIfNeeded()
                                #if canImport(UIKit) && !os(tvOS)
                                screenBrightness = Double(UIScreen.main.brightness)
                                #endif
                                dragStartBrightness = screenBrightness
                                dragStartVolume = engine.volumePercent
                                activeGestureAxis = .verticalAdjust
                            } else if isCompactInline16x9 && drag.translation.height < -44 {
                                // Natural one-handed swipe-up in 16:9 portrait companion stage enters landscape fullscreen (`[A-P3-03]`)!
                                dragStartedInSafeZone = false
                                onToggleFullscreen?()
                                return
                            }
                        }

                        switch activeGestureAxis {
                        case .horizontalSeek:
                            let spanSeconds = min(120.0, max(45.0, effectiveDuration * 0.12))
                            let deltaSec = Double(drag.translation.width / max(240.0, size.width)) * spanSeconds
                            let target = min(effectiveDuration, max(0.0, dragStartTimeSec + deltaSec))
                            scrubPreviewSec = target
                            let kind: GestureHUDKind = deltaSec >= 0 ? .seekForward : .seekBackward
                            let sign = deltaSec >= 0 ? "+" : ""
                            flashGestureHUD(kind, "\(Self.formatTimecode(target)) (\(sign)\(Int(deltaSec.rounded()))s)")
                        case .verticalAdjust:
                            guard isMobileLandscapeStyle else { break }
                            let normalized = Double(-drag.translation.height / max(180.0, size.height))
                            if drag.startLocation.x < size.width * 0.5 {
                                let updated = min(1.0, max(0.05, dragStartBrightness + normalized))
                                screenBrightness = updated
                                didModifySystemBrightness = true
                                #if canImport(UIKit) && !os(tvOS)
                                UIScreen.main.brightness = CGFloat(updated)
                                #endif
                                flashGestureHUD(.brightness, "亮度 \(Int((updated * 100).rounded()))%", progress: updated)
                            } else {
                                let newVol = min(100.0, max(0.0, dragStartVolume + normalized * 100.0))
                                engine.setVolume(newVol)
                                flashGestureHUD(.volume, "音量 \(Int(newVol.rounded()))%", progress: newVol / 100.0)
                            }
                        case .none:
                            break
                        }
                    }
                    .onEnded { _ in
                        hold2xTriggerTask?.cancel()
                        hold2xTriggerTask = nil
                        if engine.isTemporaryHold2x {
                            lastTemporaryHoldEndedAt = Date()
                            engine.endTemporarySpeedHold()
                        }
                        let endedAxis = activeGestureAxis
                        activeGestureAxis = nil
                        dragSessionEvaluated = false
                        dragStartedInSafeZone = false
                        if endedAxis == .horizontalSeek {
                            let target = scrubPreviewSec
                            isScrubbing = false
                            if allowsHorizontalSwipeSeek && !coordinator.isPlayerTouchLocked {
                                engine.seek(to: target, userInitiated: true)
                            }
                        } else if isScrubbing {
                            isScrubbing = false
                        }
                    }
            )
    }

    private func flashGestureHUD(_ kind: GestureHUDKind, _ text: String, progress: Double? = nil) {
        gestureHUDDismissTask?.cancel()
        gestureHUD = (kind, text, progress)
        gestureHUDDismissTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 1_100_000_000)
            guard !Task.isCancelled else { return }
            gestureHUD = nil
        }
    }

    public static func formatTimecode(_ seconds: Double) -> String {
        let total = max(0, Int(seconds.rounded()))
        let h = total / 3600
        let m = (total % 3600) / 60
        let s = total % 60
        if h > 0 {
            return String(format: "%d:%02d:%02d", h, m, s)
        }
        return String(format: "%02d:%02d", m, s)
    }
}

#if os(macOS)
private struct PlayerWindowTopDragStrip: NSViewRepresentable {
    func makeNSView(context: Context) -> DragStripView {
        DragStripView()
    }

    func updateNSView(_ nsView: DragStripView, context: Context) {}

    final class DragStripView: NSView {
        override var mouseDownCanMoveWindow: Bool { true }

        override func mouseDown(with event: NSEvent) {
            if event.clickCount == 2 {
                // Zoom window natively without directly reading system-wide UserDefaults key (`CA92.1` strict compliance `[CD-05]`)
                window?.zoom(nil)
            } else {
                window?.performDrag(with: event)
            }
        }
    }
}

private struct MacPlayerScrollWheelCatcher: NSViewRepresentable {
    let excludeTrailingInspectorWidth: CGFloat
    let isBlockedByModal: Bool
    let isScrubbing: Bool
    let allowCanvasWindowDrag: Bool
    let onVerticalScroll: (CGFloat) -> Void
    let onHorizontalScrub: (Double, Bool) -> Void

    func makeNSView(context: Context) -> ScrollCatcherNSView {
        let view = ScrollCatcherNSView()
        view.excludeTrailingWidth = excludeTrailingInspectorWidth
        view.isBlockedByModal = isBlockedByModal
        view.isScrubbing = isScrubbing
        view.allowCanvasWindowDrag = allowCanvasWindowDrag
        view.onVerticalScroll = onVerticalScroll
        view.onHorizontalScrub = onHorizontalScrub
        return view
    }

    func updateNSView(_ nsView: ScrollCatcherNSView, context: Context) {
        nsView.excludeTrailingWidth = excludeTrailingInspectorWidth
        nsView.isBlockedByModal = isBlockedByModal
        nsView.isScrubbing = isScrubbing
        nsView.allowCanvasWindowDrag = allowCanvasWindowDrag
        nsView.onVerticalScroll = onVerticalScroll
        nsView.onHorizontalScrub = onHorizontalScrub
    }

    final class ScrollCatcherNSView: NSView {
        var excludeTrailingWidth: CGFloat = 0
        var isBlockedByModal: Bool = false
        var isScrubbing: Bool = false
        var allowCanvasWindowDrag: Bool = false
        var onVerticalScroll: ((CGFloat) -> Void)?
        var onHorizontalScrub: ((Double, Bool) -> Void)?
        private var scrollMonitor: Any?
        private var dragMonitor: Any?
        private var canDragWindowSession: Bool = false
        private var accumulatedTrackpadScrubSec: Double = 0
        private var isTrackingHorizontalScrub = false

        override func hitTest(_ point: NSPoint) -> NSView? {
            nil
        }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if let scrollMonitor {
                NSEvent.removeMonitor(scrollMonitor)
                self.scrollMonitor = nil
            }
            if let dragMonitor {
                NSEvent.removeMonitor(dragMonitor)
                self.dragMonitor = nil
            }
            canDragWindowSession = false
            guard window != nil else { return }

            // Allow dragging the mini floating window ONLY when `leftMouseDown` starts strictly inside the
            // clear middle video band and NOT while scrubbing the bottom seek bar (`[R12-B-P1-01]`)!
            dragMonitor = NSEvent.addLocalMonitorForEvents(matching: [.leftMouseDown, .leftMouseDragged, .leftMouseUp]) { [weak self] event in
                guard let self, let win = self.window, event.window === win else {
                    return event
                }
                switch event.type {
                case .leftMouseDown:
                    let pt = self.convert(event.locationInWindow, from: nil)
                    let inSafeCanvas = pt.x >= 8 && pt.x <= self.bounds.width - 8 && pt.y >= 46 && pt.y <= self.bounds.height - 36
                    self.canDragWindowSession = self.allowCanvasWindowDrag
                        && !self.isBlockedByModal
                        && !self.isScrubbing
                        && win.attachedSheet == nil
                        && NSApp.modalWindow == nil
                        && inSafeCanvas
                    return event
                case .leftMouseUp:
                    self.canDragWindowSession = false
                    return event
                case .leftMouseDragged:
                    guard self.canDragWindowSession,
                          self.allowCanvasWindowDrag,
                          !self.isBlockedByModal,
                          !self.isScrubbing,
                          win.attachedSheet == nil,
                          NSApp.modalWindow == nil
                    else {
                        return event
                    }
                    self.canDragWindowSession = false
                    win.performDrag(with: event)
                    return nil
                default:
                    return event
                }
            }

            scrollMonitor = NSEvent.addLocalMonitorForEvents(matching: .scrollWheel) { [weak self] event in
                guard let self,
                      !self.isBlockedByModal,
                      let win = self.window,
                      event.window === win,
                      win.attachedSheet == nil,
                      NSApp.modalWindow == nil
                else {
                    return event
                }
                let localPt = self.convert(event.locationInWindow, from: nil)
                let usableWidth = max(0, self.bounds.width - self.excludeTrailingWidth)
                guard localPt.x >= 0, localPt.x <= usableWidth, localPt.y >= 0, localPt.y <= self.bounds.height else {
                    return event
                }
                // Filter out post-lift trackpad inertia momentum frames (`[A12-P1-03]`)!
                if !event.momentumPhase.isEmpty {
                    return nil
                }

                let naturalSign: CGFloat = event.isDirectionInvertedFromDevice ? -1.0 : 1.0
                if event.hasPreciseScrollingDeltas,
                   (self.isTrackingHorizontalScrub || abs(event.scrollingDeltaX) > abs(event.scrollingDeltaY) * 1.25)
                {
                    if event.phase == .began || !self.isTrackingHorizontalScrub {
                        self.isTrackingHorizontalScrub = true
                        self.accumulatedTrackpadScrubSec = 0
                    }
                    // Cocoa `scrollingDeltaX`: swiping two fingers RIGHT yields >0 under Natural Scrolling & <0 under Classic,
                    // so `-scrollingDeltaX * naturalSign` guarantees RIGHT = seek forward (+), LEFT = seek backward (-) in BOTH modes (`[MAC-B2-P1-01]`)!
                    let physicalDeltaX = -event.scrollingDeltaX * naturalSign
                    self.accumulatedTrackpadScrubSec += Double(physicalDeltaX) * 0.25
                    let isEnding = (event.phase == .ended || event.phase == .cancelled)
                    if abs(self.accumulatedTrackpadScrubSec) >= 0.5 || isEnding {
                        self.onHorizontalScrub?(self.accumulatedTrackpadScrubSec, isEnding)
                    }
                    if isEnding {
                        self.isTrackingHorizontalScrub = false
                        self.accumulatedTrackpadScrubSec = 0
                    }
                    return nil
                }

                guard abs(event.scrollingDeltaY) > abs(event.scrollingDeltaX) else {
                    return event
                }
                let physicalUpDeltaY = event.scrollingDeltaY * naturalSign
                let scaled = event.hasPreciseScrollingDeltas ? (physicalUpDeltaY * 0.22) : (physicalUpDeltaY * 2.5)
                self.onVerticalScroll?(scaled)
                return nil
            }
        }

        deinit {
            if let scrollMonitor {
                NSEvent.removeMonitor(scrollMonitor)
            }
            if let dragMonitor {
                NSEvent.removeMonitor(dragMonitor)
            }
        }
    }
}
#endif

// MARK: - Non-Recursive Parallel 4-Way Crisp Outline for Whiteout Snow & Sunset Subtitles (`[R12-B-P1-03]`)
// Uses parallel ZStack stroke layers instead of chained `.shadow()` passes so small mini-window subtitles
// stay razor-sharp with ZERO recursive dark ink blob!

private struct CinemaOutlinedSubtitleText: View {
    let text: String
    let fontSize: CGFloat
    let weight: Font.Weight
    let foreground: Color
    let lineLimit: Int
    let minimumScaleFactor: CGFloat
    let outlineEnabled: Bool
    let compact: Bool

    @ViewBuilder
    private var baseText: some View {
        Text(text)
            .font(.system(size: fontSize, weight: weight))
            .multilineTextAlignment(.center)
            .lineLimit(lineLimit)
            .minimumScaleFactor(minimumScaleFactor)
    }

    var body: some View {
        if outlineEnabled {
            let d: CGFloat = fontSize < 13.0 ? 0.68 : (compact ? 0.86 : 1.18)
            let outlineColor = Color.black.opacity(0.92)
            ZStack {
                baseText.foregroundStyle(outlineColor).offset(x: -d, y: 0).accessibilityHidden(true)
                baseText.foregroundStyle(outlineColor).offset(x: d, y: 0).accessibilityHidden(true)
                baseText.foregroundStyle(outlineColor).offset(x: 0, y: -d).accessibilityHidden(true)
                baseText.foregroundStyle(outlineColor).offset(x: 0, y: d).accessibilityHidden(true)
                baseText.foregroundStyle(outlineColor).offset(x: -d * 0.72, y: -d * 0.72).accessibilityHidden(true)
                baseText.foregroundStyle(outlineColor).offset(x: d * 0.72, y: -d * 0.72).accessibilityHidden(true)
                baseText.foregroundStyle(outlineColor).offset(x: -d * 0.72, y: d * 0.72).accessibilityHidden(true)
                baseText.foregroundStyle(outlineColor).offset(x: d * 0.72, y: d * 0.72).accessibilityHidden(true)
                baseText
                    .foregroundStyle(foreground)
                    .shadow(color: Color.black.opacity(0.48), radius: compact ? 1.6 : 2.0, x: 0, y: 1.0)
            }
        } else {
            baseText
                .foregroundStyle(foreground)
                .shadow(color: Color.black.opacity(0.32), radius: 1.4, x: 0, y: 0.7)
        }
    }
}
