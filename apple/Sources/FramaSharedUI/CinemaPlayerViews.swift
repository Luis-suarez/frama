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
    case qualityAndDiagnostics = "画质定时"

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
    @State private var activeGestureAxis: ActiveGestureAxis?
    @State private var dragStartedInSafeZone = false
    @State private var didConsumeTemporaryHoldInPress = false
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

    public init(
        coordinator: FramaAppCoordinator,
        isMobileLandscapeStyle: Bool = false,
        isEmbeddedInline16x9: Bool = false,
        avoidDynamicIslandLeadingInset: CGFloat = 0,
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
        let fallbackTopLead = max(20, avoidDynamicIslandLeadingInset)
        self.topBarLeadingInset = topBarLeadingInset ?? fallbackTopLead
        self.topBarTrailingSafeInset = topBarTrailingSafeInset
        let resolvedStageH = stageHorizontalInset ?? (isMobileLandscapeStyle ? max(24, avoidDynamicIslandLeadingInset) : 24)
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
        max(12, topBarTrailingSafeInset + 8)
    }

    private func responsiveDrawerWidth(for viewportWidth: CGFloat) -> CGFloat {
        if isMobileLandscapeStyle {
            // When Dynamic Island sits on the right (`topBarTrailingSafeInset > 36`), narrow drawer to `~268pt`
            // so left-stage subtitles and controls retain generous cinema breathing room (`[A11-P2-02]`)!
            if topBarTrailingSafeInset > 36 {
                return min(270, max(248, floor(viewportWidth * 0.308)))
            }
            return min(ObsidianMetrics.mobileFloatingDrawerWidth, max(252, floor(viewportWidth * 0.34)))
        }
        return ObsidianMetrics.desktopInspectorWidth
    }

    private func activeInspectorReservedTrailing(for viewportWidth: CGFloat) -> CGFloat {
        guard coordinator.isPlayerInspectorVisible && !coordinator.isPlayerTouchLocked else {
            return stageHorizontalInset
        }
        let drawerW = responsiveDrawerWidth(for: viewportWidth)
        return drawerW + floatingDrawerTrailingMargin + 14
    }

    /// Only render SwiftUI text subtitles when `libmpv` is NOT rendering native ASS/SRT video frames
    /// (e.g. headless test probe, iOS external SRT/ASS cues, or audio-only background drama mode)
    /// — NEVER fabricate hardcoded static sentences on silent scenes!
    private var shouldRenderOverlaySubtitleText: Bool {
        guard engine.selectedSubtitleTrackID != 0,
              !engine.currentSubtitleText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        else {
            return false
        }
        #if os(macOS)
        return engine.isHeadless || engine.isAudioOnlyBackground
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
            let isShortLandscape = !isCompactInline16x9 && isMobileLandscapeStyle && geo.size.height < 460
            let inspectorReservedTrailing = activeInspectorReservedTrailing(for: geo.size.width)
            // On compact iPhone landscape (874x402), hide main top/bottom chrome while right floating drawer is open!
            let hideChromeForMobileDrawer = isShortLandscape && coordinator.isPlayerInspectorVisible
            let leftStageInsetForDrawer: CGFloat = (leadingSafeInset <= 28) ? 24 : leadingSafeInset

            ZStack {
                // 1. Visual Stage: Artwork poster/backdrop + real Metal EDR / AVFoundation hardware video surface
                Color.black.ignoresSafeArea()

                if let item = coordinator.nowPlayingItem {
                    FramaArtworkView(
                        artworkSource: coordinator.nowPlayingEpisode?.stillArtwork ?? item.backdropArtwork ?? item.posterArtwork,
                        role: .backdrop,
                        authContext: coordinator.activeAuthContext,
                        expectedServerID: item.serverId,
                        fallbackTitle: item.title
                    )
                    .ignoresSafeArea()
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
                    .ignoresSafeArea()
                }

                // Graphical Bitmap Subtitle Layer (Blu-ray PGS / DVD VobSub / DVB from MKV/TS)
                if engine.selectedSubtitleTrackID != 0,
                   !engine.isAudioOnlyBackground,
                   let bmpCue = engine.currentSubtitleBitmap
                {
                    #if os(macOS)
                    Image(nsImage: NSImage(cgImage: bmpCue.cgImage, size: NSSize(width: bmpCue.cgImage.width, height: bmpCue.cgImage.height)))
                        .resizable()
                        .interpolation(.high)
                        .frame(
                            width: geo.size.width * bmpCue.normalizedRect.width,
                            height: geo.size.height * bmpCue.normalizedRect.height
                        )
                        .position(
                            x: geo.size.width * bmpCue.normalizedRect.midX,
                            y: geo.size.height * bmpCue.normalizedRect.midY
                        )
                        .allowsHitTesting(false)
                    #else
                    Image(uiImage: UIImage(cgImage: bmpCue.cgImage))
                        .resizable()
                        .interpolation(.high)
                        .frame(
                            width: geo.size.width * bmpCue.normalizedRect.width,
                            height: geo.size.height * bmpCue.normalizedRect.height
                        )
                        .position(
                            x: geo.size.width * bmpCue.normalizedRect.midX,
                            y: geo.size.height * bmpCue.normalizedRect.midY
                        )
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

                // 3. Bilingual Hierarchical Dual-Shadow Subtitle Overlay (Preserved in 360x204/480x270 mini float & 16:9 companion, fades while scrubbing!)
                if shouldRenderOverlaySubtitleText && !isScrubbing {
                    VStack {
                        Spacer()
                        let isUltraTinyMini = isMacMiniFloat && geo.size.height < 220
                        let compactSkipActive = isCompactInline16x9 && !coordinator.isPlayerPureCleanMode && isContextualSkipOrNextPillVisible
                        let baseFontSize: CGFloat = isCompactInline16x9
                            ? 11.5
                            : (isMacMiniFloat ? (isUltraTinyMini ? 11.5 : 12.0) : (hideChromeForMobileDrawer ? 12.5 : (isShortLandscape ? 14.5 : 18.0)))
                        let leadingSubInset: CGFloat = isCompactInline16x9
                            ? 14
                            : (isMacMiniFloat ? 10 : (hideChromeForMobileDrawer ? leftStageInsetForDrawer : stageHorizontalInset))
                        let trailingSubInset: CGFloat = isCompactInline16x9
                            ? 14
                            : (isMacMiniFloat ? 10 : (hideChromeForMobileDrawer ? (inspectorReservedTrailing + 10) : inspectorReservedTrailing))
                        let bottomClearance: CGFloat = isCompactInline16x9
                            ? (coordinator.isPlayerPureCleanMode ? 12 : (compactSkipActive ? 116 : 80))
                            : (isMacMiniFloat
                                ? (coordinator.isPlayerPureCleanMode ? 10 : 44)
                                : (hideChromeForMobileDrawer
                                    ? max(66, bottomSafeInset + 48)
                                    : (coordinator.isPlayerPureCleanMode ? max(22, bottomSafeInset + 6) : (isShortLandscape ? 116 : 168))))
                        bilingualSubtitleBlock(
                            baseFontSize: baseFontSize * CGFloat(engine.subtitleScale),
                            preferSinglePrimaryLine: isCompactInline16x9 || isMacMiniFloat,
                            compactMiniStagePill: isCompactInline16x9 || isMacMiniFloat,
                            // Preserve bilingual 2nd line on 16:9 & 480x270 mini stage unless ultra-tiny (<220pt), skip pill is colliding, or user opted out (`[LOCK-COMPACT-BILINGUAL-SUBTITLE, A12-P1-04]`)!
                            hideSecondaryLine: isUltraTinyMini || compactSkipActive || ((isCompactInline16x9 || isMacMiniFloat) && coordinator.compactStageMainSubtitleOnly)
                        )
                        .padding(.leading, leadingSubInset)
                        .padding(.trailing, trailingSubInset)
                        .frame(maxWidth: .infinity)
                        .padding(.bottom, bottomClearance)
                        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: coordinator.isPlayerPureCleanMode)
                    }
                    .allowsHitTesting(false)
                }

                // 3b. Top-Left Quick Exit + Slim Single-Row Left-Stage Mini Transport while iPhone Landscape Drawer is open (`[A11-P2-02, C11-P2-03, A12-P2]`)!
                if hideChromeForMobileDrawer && !coordinator.isPlayerTouchLocked {
                    VStack {
                        HStack {
                            Button {
                                Task { await coordinator.stopAndClosePlayer() }
                            } label: {
                                HStack(spacing: 4) {
                                    Image(systemName: "chevron.left")
                                        .font(.system(size: 12.5, weight: .bold))
                                    Text("返回")
                                        .font(.system(size: 12.5, weight: .semibold))
                                }
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 12)
                                .frame(minHeight: 34)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.54)
                                        .clipShape(Capsule(style: .circular))
                                )
                                .overlay(Capsule(style: .circular).strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                                .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                            .accessibilityLabel("退出播放并返回片库")
                            Spacer()
                        }
                        .padding(.leading, leftStageInsetForDrawer)
                        .padding(.top, max(10, geo.safeAreaInsets.top + 6))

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

                            Text("\(Self.formatTimecode(displayedTimeSec)) / \(Self.formatTimecode(effectiveDuration))")
                                .font(.system(size: 10, weight: .semibold, design: .monospaced))
                                .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.92))
                                .fixedSize(horizontal: true, vertical: false)
                                .padding(.trailing, 8)
                        }
                        .padding(.leading, 4)
                        .frame(maxWidth: 356)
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
                        .padding(.bottom, max(8, bottomSafeInset - 3))
                    }
                    .transition(.opacity)
                }

                // 4. Temporary 2.0x Hold Pill (Amber Gold Accent), Contextual Gesture HUD (with Progress Bar) or Keyboard Shortcut Feedback Pill!
                if engine.isTemporaryHold2x || gestureHUD != nil || coordinator.transientPlayerHUD != nil {
                    let isHold2x = engine.isTemporaryHold2x
                    let activeIcon: String = isHold2x
                        ? GestureHUDKind.speedHold.iconName
                        : (gestureHUD?.kind.iconName ?? coordinator.transientPlayerHUD?.systemImage ?? "sparkles")
                    let activeText: String = isHold2x
                        ? "2.0× 倍速快播中"
                        : (gestureHUD?.text ?? coordinator.transientPlayerHUD?.text ?? "")
                    let barProgress: Double? = isHold2x ? nil : gestureHUD?.progress
                    let topChromeCurrentlyVisible = !coordinator.isPlayerPureCleanMode
                        && !hideChromeForMobileDrawer
                        && !coordinator.isPlayerTouchLocked
                    let hudTopClearance: CGFloat = topChromeCurrentlyVisible
                        ? ((isCompactInline16x9 || isMacMiniFloat) ? 46 : max(68, geo.safeAreaInsets.top + 56))
                        : ((isCompactInline16x9 || isMacMiniFloat) ? 8 : max(20, geo.safeAreaInsets.top + 10))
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
                        VStack {
                            HStack {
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
                                .padding(.leading, topBarLeadingInset)
                                Spacer()
                            }
                            Spacer()
                        }
                        .padding(.top, 14)
                        .transition(.opacity)
                    } else {
                        // Hidden keyboard/accessibility unlock fallback so keyboard/assistive users are NEVER trapped!
                        VStack {
                            HStack {
                                Button("解锁播放画面") {
                                    lockBadgeHideTask?.cancel()
                                    coordinator.isPlayerTouchLocked = false
                                    scheduleHUDAutoHide()
                                }
                                .buttonStyle(.plain)
                                .frame(width: 44, height: 44)
                                .opacity(0.01)
                                .accessibilityLabel("屏幕已锁定，点击解锁播放画面")
                                .padding(.leading, topBarLeadingInset)
                                Spacer()
                            }
                            Spacer()
                        }
                        .padding(.top, 14)
                    }
                } else if !coordinator.isPlayerPureCleanMode && !hideChromeForMobileDrawer {
                    if isCompactInline16x9 {
                        compactInline16x9Controls
                    } else if isMacMiniFloat {
                        // ALL macOS mini floating windows (`< 660x380`, covering both `480x270` and `360x204`)
                        // share the single-row ultra-clean dock guaranteeing 64.7%..73.3% >= 62% clear center (`[B9-P1-03]`)!
                        macUltraCompactMiniFloatControls
                    } else {
                        // 7. Light-Transparent Edge Scrims: Center strictly >= 62% zero-mask clear across ALL viewports!
                        VStack(spacing: 0) {
                            let topBarTrailingInset: CGFloat = isMobileLandscapeStyle
                                ? inspectorReservedTrailing
                                : max(stageHorizontalInset, topBarTrailingSafeInset + 16)
                            ZStack(alignment: .top) {
                                CinemaTopEdgeScrim()
                                    .frame(height: isShortLandscape ? 48 : 88)
                                topControlBar(isShortLandscape: isShortLandscape, isMiniFloatWindow: false)
                                    .padding(.leading, topBarLeadingInset)
                                    .padding(.trailing, topBarTrailingInset)
                                    .padding(.top, isShortLandscape ? 6 : 8)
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
                                    desktopFloatingHUDDock(isCompactMiniFloat: false)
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
                        contextualSkipAndNextRow
                            .padding(.horizontal, stageHorizontalInset)
                            .padding(.bottom, max(18, bottomSafeInset + 6))
                    }
                    .transition(.opacity)
                }

                // 8. Right-Side Compact Rounded Liquid-Glass Floating Card (Responsive 252..304pt Mobile/iPad, 336pt Mac!)
                if coordinator.isPlayerInspectorVisible && !coordinator.isPlayerTouchLocked && !isCompactInline16x9 && !isMacMiniFloat {
                    HStack {
                        Spacer()
                        floatingInspectorDrawer
                            .frame(width: responsiveDrawerWidth(for: geo.size.width))
                            .frame(
                                maxHeight: isShortLandscape
                                    ? max(220, geo.size.height - 24)
                                    : min(556, max(360, geo.size.height - 184))
                            )
                            .padding(.vertical, 12)
                            .padding(.trailing, floatingDrawerTrailingMargin)
                    }
                    .transition(reduceMotion ? .opacity : .move(edge: .trailing).combined(with: .opacity))
                }
            }
            #if os(macOS)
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
            screenBrightness = Double(UIScreen.main.brightness)
            #endif
            if coordinator.nowPlayingItem?.kind == .series {
                inspectorTab = .episodes
            } else {
                inspectorTab = .tracks
            }
            engine.setControlsOverlayVisible(!coordinator.isPlayerPureCleanMode)
            scheduleHUDAutoHide()
        }
        .onDisappear {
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
                    engine.endTemporarySpeedHold()
                }
                if !isBarScrubGestureLive && isScrubbing {
                    isScrubbing = false
                }
                activeGestureAxis = nil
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
        #if canImport(UIKit)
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
        .onChange(of: coordinator.isPlayerInspectorVisible) { _, inspectorOpen in
            if isMobileLandscapeStyle {
                engine.setControlsOverlayVisible(!inspectorOpen && !coordinator.isPlayerPureCleanMode)
            } else {
                engine.setInspectorDrawerInset(inspectorOpen ? Double(ObsidianMetrics.desktopInspectorWidth + 24) : 0)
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
        VStack(spacing: compactMiniStagePill ? 1.5 : (preferSinglePrimaryLine ? 1.5 : 3)) {
            if let primary = lines.first {
                Text(primary)
                    .font(.system(size: baseFontSize, weight: .semibold))
                    .foregroundStyle(Color.white)
                    .multilineTextAlignment(.center)
                    .lineLimit(preferSinglePrimaryLine ? 1 : 2)
                    .minimumScaleFactor(preferSinglePrimaryLine ? 0.80 : 0.92)
                    .shadow(color: Color.black.opacity(0.95), radius: 1.5, x: 0, y: 1)
                    .shadow(color: Color.black.opacity(useBackdropPill ? 0.35 : 0.84), radius: 6.5, x: 0, y: 1.5)
            }
            if lines.count > 1 && !hideSecondaryLine {
                let secondary = lines.dropFirst().joined(separator: " ")
                let subSize = compactMiniStagePill ? max(9.8, baseFontSize * 0.84) : max(10.5, baseFontSize * 0.78)
                Text(secondary)
                    .font(.system(size: subSize, weight: .medium))
                    .foregroundStyle(Color(red: 0xE6 / 255.0, green: 0xEC / 255.0, blue: 0xF7 / 255.0))
                    .multilineTextAlignment(.center)
                    .lineLimit(1)
                    .minimumScaleFactor(0.84)
                    .shadow(color: Color.black.opacity(0.96), radius: 1.4, x: 0, y: 0.8)
                    .shadow(color: Color.black.opacity(0.80), radius: 5.5, x: 0, y: 1.5)
            }
        }
        .padding(.horizontal, useBackdropPill ? (compactMiniStagePill ? 9 : 13) : 4)
        .padding(.vertical, useBackdropPill ? (compactMiniStagePill ? 3.5 : 5) : 0)
        .background(
            Group {
                if useBackdropPill {
                    // High-contrast translucent cinema ink veil (`0.62` + `.ultraThinMaterial`, ZERO harsh white border, `[B11-P1-05]`):
                    // guarantees >= 6.4:1 primary & >= 5.3:1 secondary WCAG AA+ contrast on pure Arctic snow!
                    ZStack {
                        RoundedRectangle(cornerRadius: compactMiniStagePill ? 7 : 9, style: .continuous)
                            .fill(.ultraThinMaterial)
                        RoundedRectangle(cornerRadius: compactMiniStagePill ? 7 : 9, style: .continuous)
                            .fill(Color(red: 8 / 255.0, green: 9 / 255.0, blue: 15 / 255.0).opacity(compactMiniStagePill ? 0.60 : 0.62))
                    }
                    .overlay(
                        RoundedRectangle(cornerRadius: compactMiniStagePill ? 7 : 9, style: .continuous)
                            .strokeBorder(Color.black.opacity(0.24), lineWidth: 0.5)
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
        case .failed(let message):
            VStack(spacing: 12) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(.system(size: 26, weight: .semibold))
                    .foregroundStyle(ObsidianPalette.dangerRose)
                Text("无法播放当前片源")
                    .font(.system(size: 15.5, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                Text(message)
                    .font(.system(size: 12.5))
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

    private var macUltraCompactMiniFloatControls: some View {
        VStack(spacing: 0) {
            ZStack(alignment: .top) {
                CinemaTopEdgeScrim().frame(height: 32)
                HStack(spacing: 5) {
                    Button {
                        Task { await coordinator.stopAndClosePlayer() }
                    } label: {
                        Image(systemName: "chevron.left")
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: 26, height: 26)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.54)
                                    .clipShape(Circle())
                            )
                            .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.75))
                    }
                    .obsidianGlassButton()
                    .help("退出播放并返回片库 (Esc)")
                    .accessibilityLabel("退出播放并返回片库")

                    Text(coordinator.nowPlayingItem?.title ?? "正在播放")
                        .font(.system(size: 11.5, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .lineLimit(1)
                        .truncationMode(.tail)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3.5)
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 7, tintOpacity: 0.54)
                        )
                        .layoutPriority(-1)

                    Spacer(minLength: 4)

                    Button {
                        coordinator.isFloatOnTopEnabled.toggle()
                    } label: {
                        Image(systemName: coordinator.isFloatOnTopEnabled ? "pin.fill" : "pin")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(coordinator.isFloatOnTopEnabled ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                            .frame(width: 26, height: 26)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: coordinator.isFloatOnTopEnabled ? 0.64 : 0.52)
                                    .clipShape(Circle())
                            )
                            .overlay(
                                Circle().strokeBorder(
                                    coordinator.isFloatOnTopEnabled ? ObsidianPalette.accentGold.opacity(0.75) : ObsidianPalette.borderGlassHighlight,
                                    lineWidth: 0.85
                                )
                            )
                    }
                    .obsidianGlassButton()
                    .help(coordinator.isFloatOnTopEnabled ? "取消窗口置顶 (⌘⇧T)" : "保持窗口置顶 (⌘⇧T)")
                    .accessibilityLabel(coordinator.isFloatOnTopEnabled ? "取消窗口置顶" : "保持窗口置顶")

                    Button {
                        coordinator.requestRestoreStandardMacPlayerWindow()
                    } label: {
                        Image(systemName: "macwindow")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: 26, height: 26)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.52)
                                    .clipShape(Circle())
                            )
                            .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.75))
                    }
                    .obsidianGlassButton()
                    .help("还原标准播放大窗 (⌘⇧M)")
                    .accessibilityLabel("还原标准播放窗口")
                }
                .padding(.leading, topBarLeadingInset <= 28 ? 12 : max(78, topBarLeadingInset))
                .padding(.trailing, 8)
                .padding(.top, 4)
            }
            .onHover { h in
                isHoveringHUDControls = h
                if h { hudAutoHideTask?.cancel() } else { scheduleHUDAutoHide() }
            }

            Spacer(minLength: 0)

            ZStack(alignment: .bottom) {
                CinemaBottomEdgeScrim().frame(height: 40)
                HStack(spacing: 5) {
                    Button {
                        engine.setMuted(!engine.isMuted)
                    } label: {
                        Image(systemName: engine.isMuted || engine.volumePercent < 1 ? "speaker.slash.fill" : "speaker.wave.2.fill")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: 24, height: 26)
                    }
                    .obsidianGlassButton()
                    .accessibilityLabel(engine.isMuted ? "取消静音" : "静音")

                    Button {
                        engine.seekRelative(by: -10)
                    } label: {
                        Image(systemName: "gobackward.10")
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: 22, height: 26)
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
                            .font(.system(size: 11.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.ctaText)
                            .frame(width: 26, height: 26)
                            .background(ObsidianPalette.ctaFill, in: Circle())
                    }
                    .obsidianPrimaryCTAButton()
                    .accessibilityLabel(engine.state.isActivePlaying ? "暂停" : "播放")

                    Button {
                        engine.seekRelative(by: 10)
                    } label: {
                        Image(systemName: "goforward.10")
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: 22, height: 26)
                    }
                    .obsidianGlassButton()
                    .accessibilityLabel("快进 10 秒")

                    accessibleScrubBar(trackHeight: 3.5, knobSize: 10, hitPaddingTop: 8, hitPaddingBottom: 8)
                        .frame(height: 18)

                    Text("\(Self.formatTimecode(displayedTimeSec)) / \(Self.formatTimecode(effectiveDuration))")
                        .font(.system(size: 10, weight: .semibold, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.95))
                        .fixedSize(horizontal: true, vertical: false)

                    if let onToggleFullscreen {
                        Button {
                            coordinator.prepareEnterFullscreenFromMiniWindow()
                            onToggleFullscreen()
                        } label: {
                            Image(systemName: "arrow.up.left.and.arrow.down.right")
                                .font(.system(size: 11, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 26, height: 26)
                        }
                        .obsidianGlassButton()
                        .help("进入全屏播放 (F)")
                        .accessibilityLabel("全屏播放")
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(
                    LiquidGlassCapsuleBackground(cornerRadius: 12, tintOpacity: 0.56)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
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
                HStack(spacing: 4) {
                    Button {
                        Task { await coordinator.stopAndClosePlayer() }
                    } label: {
                        HStack(spacing: 4) {
                            Image(systemName: "chevron.left")
                                .font(.system(size: 11.5, weight: .bold))
                            Text("关闭")
                                .font(.system(size: 11.5, weight: .semibold))
                        }
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 10)
                        .frame(height: 26)
                        .background(
                            LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.52)
                                .clipShape(Capsule())
                        )
                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                        .frame(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget, alignment: .topLeading)
                        .contentShape(Rectangle())
                    }
                    .obsidianGlassButton()
                    .accessibilityLabel("关闭播放器")

                    Spacer()

                    if let airPlayButtonBuilder {
                        airPlayButtonBuilder()
                            .frame(width: 26, height: 26)
                            .frame(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget, alignment: .top)
                            .contentShape(Rectangle())
                    }

                    let canMiniPiP = pipController.isSupportedAndReady || pipController.isActive || engine.canEnterSystemPiPOnDemand
                    if canMiniPiP {
                        Button {
                            coordinator.togglePictureInPicture()
                        } label: {
                            Image(systemName: pipController.isActive ? "pip.exit" : "pip.enter")
                                .font(.system(size: 11.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 26, height: 26)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                        .clipShape(Circle())
                                )
                                .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                                .frame(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget, alignment: .top)
                                .contentShape(Rectangle())
                        }
                        .obsidianGlassButton()
                        .accessibilityLabel("画中画")
                    }

                    Menu {
                        ForEach([0.75, 1.0, 1.25, 1.5, 2.0], id: \.self) { spd in
                            Button(String(format: "%.2gx 倍速", spd)) {
                                engine.setSpeed(spd)
                            }
                        }
                    } label: {
                        Text(String(format: "%.2gx", engine.playbackSpeed))
                            .font(.system(size: 11, weight: .bold, design: .monospaced))
                            .foregroundStyle(engine.playbackSpeed == 1.0 ? ObsidianPalette.textPrimary : ObsidianPalette.accentGold)
                            .padding(.horizontal, 8)
                            .frame(height: 26)
                            .background(
                                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.50)
                                    .clipShape(Capsule())
                            )
                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                            .frame(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget, alignment: .topTrailing)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("播放倍速")
                }
                .padding(.horizontal, 12)
                .padding(.top, 4)
            }

            Spacer(minLength: 0)

            // Contextual Skip Intro / Next Episode floating pill in 16:9 Portrait Mode (`[A9-P1-04]`)!
            contextualSkipAndNextRow
                .padding(.horizontal, 12)
                .padding(.bottom, 2)

            ZStack(alignment: .bottom) {
                CinemaBottomEdgeScrim().frame(height: 52)
                VStack(spacing: 0) {
                    // Unidirectional UPWARD touch expansion (`hitPaddingTop: 30, hitPaddingBottom: 0` -> 44pt HIG target!)
                    // -> ZERO overlap with 44x44pt transport buttons below (`[B11-P1-04, A11-P1-08, C12-P2-05]`)!
                    accessibleScrubBar(trackHeight: 3.5, knobSize: 11, hitPaddingTop: 30, hitPaddingBottom: 0)
                        .frame(height: 14)

                    HStack(spacing: 2) {
                        Button {
                            engine.togglePlayPause()
                            if !engine.state.isActivePlaying {
                                coordinator.nowPlaying.notifyManualPause()
                            }
                        } label: {
                            Image(systemName: engine.state.isActivePlaying ? "pause.fill" : "play.fill")
                                .font(.system(size: 12, weight: .bold))
                                .foregroundStyle(ObsidianPalette.ctaText)
                                .frame(width: 28, height: 28)
                                .background(ObsidianPalette.ctaFill, in: Circle())
                                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                .contentShape(Rectangle())
                        }
                        .obsidianPrimaryCTAButton()
                        .accessibilityLabel(engine.state.isActivePlaying ? "暂停" : "播放")

                        Button {
                            engine.seekRelative(by: -10)
                        } label: {
                            Image(systemName: "gobackward.10")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 26, height: 26)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.52)
                                        .clipShape(Circle())
                                )
                                .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.65))
                                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                .contentShape(Rectangle())
                        }
                        .obsidianGlassButton()
                        .accessibilityLabel("快退 10 秒")

                        Button {
                            engine.seekRelative(by: 10)
                        } label: {
                            Image(systemName: "goforward.10")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 26, height: 26)
                                .background(
                                    LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.52)
                                        .clipShape(Circle())
                                )
                                .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.65))
                                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                .contentShape(Rectangle())
                        }
                        .obsidianGlassButton()
                        .accessibilityLabel("快进 10 秒")

                        timecodeMicroPill(
                            "\(Self.formatTimecode(displayedTimeSec)) / \(Self.formatTimecode(effectiveDuration))",
                            fontSize: 10.5
                        )

                        Spacer(minLength: 4)

                        if let onToggleFullscreen {
                            Button(action: onToggleFullscreen) {
                                Image(systemName: "arrow.up.left.and.arrow.down.right")
                                    .font(.system(size: 12, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .frame(width: 28, height: 28)
                                    .background(
                                        LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: 0.52)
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
                }
                .padding(.horizontal, 14)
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
                LiquidGlassCapsuleBackground(cornerRadius: 999, tintOpacity: isActive ? 0.64 : 0.48)
                    .clipShape(Circle())
            )
            .overlay(
                Circle().strokeBorder(
                    isActive ? ObsidianPalette.accentGold.opacity(0.82) : ObsidianPalette.borderGlassHighlight,
                    lineWidth: isActive ? 1.15 : 0.8
                )
            )
            .higTouchTarget()
    }

    private func topControlBar(isShortLandscape: Bool, isMiniFloatWindow: Bool = false) -> some View {
        HStack(spacing: isMiniFloatWindow ? 6 : 10) {
            Button {
                Task { await coordinator.stopAndClosePlayer() }
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: "chevron.left")
                        .font(.system(size: 13.5, weight: .bold))
                    if !isMiniFloatWindow {
                        Text("返回")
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
            .buttonStyle(.plain)
            .fixedSize(horizontal: true, vertical: false)
            .help("退出播放并返回片库 (Esc)")
            .accessibilityLabel("退出播放并返回片库")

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
                                .font(.system(size: 12, weight: .medium))
                                .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.95))
                                .lineLimit(1)
                                .truncationMode(.tail)
                                .cinemaDualTextShadow()
                        }
                        if let src = coordinator.nowPlayingSource, !isShortLandscape {
                            if coordinator.nowPlayingEpisode != nil {
                                Text("·")
                                    .font(.system(size: 12, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.75))
                                    .cinemaDualTextShadow()
                            }
                            Text("\(src.resolutionBadge) · \(engine.toneMappingMode.badgeLabel)")
                                .font(.system(size: 12, weight: .medium))
                                .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.95))
                                .lineLimit(1)
                                .cinemaDualTextShadow()
                        }
                    }
                }
            }
            .padding(.horizontal, isMiniFloatWindow ? 9 : 11)
            .padding(.vertical, isMiniFloatWindow ? 4 : 5)
            .background(
                LiquidGlassCapsuleBackground(cornerRadius: 10, tintOpacity: 0.54)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .strokeBorder(Color.white.opacity(0.18), lineWidth: 0.75)
            )
            .layoutPriority(-1)

            Spacer(minLength: 8)

            if let airPlayButtonBuilder {
                topIconWellSurface {
                    airPlayButtonBuilder()
                        .frame(width: 24, height: 24)
                }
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
                .buttonStyle(.plain)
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
                            // Distinct icon from system PiP (`pip.enter`) so MP4/HLS toolbars NEVER show twin icons (`[LOCK-DISTINCT-MINI-VS-PIP-ICON]`)!
                            Image(systemName: coordinator.isMiniPlayerModeEnabled ? "macwindow" : "rectangle.bottomthird.inset.filled")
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
                .buttonStyle(.plain)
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
                .buttonStyle(.plain)
                .help("画质、倍速与睡眠定时面板")
                .accessibilityLabel("播放设置面板")
            }
        }
    }

    // MARK: - macOS Desktop Centered Liquid-Glass HUD Dock (IINA / Apple TV+ Craft + 1-Tap Direct Buttons!)

    private func timecodeMicroPill(_ text: String, fontSize: CGFloat = 12) -> some View {
        Text(text)
            .font(.system(size: fontSize, weight: .semibold, design: .monospaced))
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
            ZStack(alignment: .leading) {
                Capsule()
                    .fill(Color.white.opacity(0.24))
                    .frame(height: 4)
                Capsule()
                    .fill(Color.white.opacity(0.92))
                    .frame(width: max(4, w * CGFloat(vol)), height: 4)
                Circle()
                    .fill(Color.white)
                    .frame(width: 11, height: 11)
                    .shadow(color: Color.black.opacity(0.45), radius: 2, x: 0, y: 1)
                    .offset(x: max(0, min(w - 11, w * CGFloat(vol) - 5.5)))
            }
            .frame(maxHeight: .infinity)
            .padding(.vertical, 14)
            .contentShape(Rectangle())
            .padding(.vertical, -14)
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        let pct = min(100.0, max(0.0, Double(value.location.x / w) * 100.0))
                        engine.setVolume(pct)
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

    private func desktopFloatingHUDDock(isCompactMiniFloat: Bool = false) -> some View {
        VStack(spacing: isCompactMiniFloat ? 6 : 10) {
            if !isCompactMiniFloat {
                contextualSkipAndNextRow
                    .frame(maxWidth: ObsidianMetrics.desktopHudDockMaxWidth)
            }

            LiquidGlassPanel(cornerRadius: isCompactMiniFloat ? 14 : 18, padding: isCompactMiniFloat ? 8 : 14, tintOpacity: 0.16) {
                VStack(spacing: isCompactMiniFloat ? 3 : 6) {
                    HStack(spacing: isCompactMiniFloat ? 8 : 12) {
                        Text(Self.formatTimecode(displayedTimeSec))
                            .font(.system(size: isCompactMiniFloat ? 11 : 12, weight: .semibold, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.94))
                            .lineLimit(1)
                            .fixedSize(horizontal: true, vertical: false)

                        accessibleScrubBar(trackHeight: isCompactMiniFloat ? 4 : 5, knobSize: isCompactMiniFloat ? 11 : 13)
                            .frame(height: isCompactMiniFloat ? 26 : ObsidianMetrics.minTouchTarget)

                        Text("-\(Self.formatTimecode(max(0, effectiveDuration - displayedTimeSec)))")
                            .font(.system(size: isCompactMiniFloat ? 11 : 12, weight: .semibold, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.94))
                            .lineLimit(1)
                            .fixedSize(horizontal: true, vertical: false)
                    }

                    HStack(spacing: isCompactMiniFloat ? 4 : 8) {
                        // Left: Volume + Speed
                        Button {
                            engine.setMuted(!engine.isMuted)
                        } label: {
                            Image(systemName: engine.isMuted || engine.volumePercent < 1 ? "speaker.slash.fill" : "speaker.wave.2.fill")
                                .font(.system(size: 14.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .higTouchTarget()
                        }
                        .buttonStyle(.plain)
                        .help(engine.isMuted ? "取消静音 (M)" : "静音 (M)")
                        .accessibilityLabel(engine.isMuted ? "取消静音" : "静音")

                        if !isCompactMiniFloat {
                            customSlimVolumeBar
                                .help("调节音量 (↑ / ↓)")

                            Menu {
                                ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                                    Button {
                                        engine.setSpeed(spd)
                                    } label: {
                                        HStack {
                                            Text(String(format: "%.2gx 倍速", spd))
                                            if abs(engine.playbackSpeed - spd) < 0.01 {
                                                Image(systemName: "checkmark")
                                            }
                                        }
                                    }
                                }
                            } label: {
                                Text(String(format: "%.2gx", engine.playbackSpeed))
                                    .font(.system(size: 12.5, weight: .bold, design: .monospaced))
                                    .foregroundStyle(engine.playbackSpeed == 1.0 ? ObsidianPalette.textSecondary : ObsidianPalette.accentGold)
                                    .lineLimit(1)
                                    .fixedSize(horizontal: true, vertical: false)
                                    .padding(.horizontal, 8)
                                    .frame(minHeight: 32)
                                    .background(Color.white.opacity(0.08), in: Capsule())
                            }
                            .buttonStyle(.plain)
                            .higTouchTarget(minWidth: 50, minHeight: ObsidianMetrics.minTouchTarget)
                            .help("切换播放倍速 ([ / ])")
                            .accessibilityLabel("播放倍速")
                            .accessibilityValue(String(format: "%.2gx", engine.playbackSpeed))
                        }

                        Spacer(minLength: isCompactMiniFloat ? 2 : 8)

                        if coordinator.nowPlayingItem?.kind == .series && !isCompactMiniFloat {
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
                            .help("播放上一集 (P)")
                            .accessibilityLabel("播放上一集")
                        }

                        // Center: Transport Core (-10s, Play/Pause Pure White Circle, +10s, Next Episode)
                        Button {
                            engine.seekRelative(by: -10)
                        } label: {
                            Image(systemName: "gobackward.10")
                                .font(.system(size: isCompactMiniFloat ? 15 : 17, weight: .semibold))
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
                                .font(.system(size: isCompactMiniFloat ? 16 : 19, weight: .bold))
                                .foregroundStyle(ObsidianPalette.ctaText)
                                .frame(width: isCompactMiniFloat ? 36 : 44, height: isCompactMiniFloat ? 36 : 44)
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
                                .font(.system(size: isCompactMiniFloat ? 15 : 17, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .higTouchTarget()
                        }
                        .obsidianGlassButton()
                        .help("快进 10 秒 (→)")
                        .accessibilityLabel("快进 10 秒")

                        if coordinator.nowPlayingItem?.kind == .series && !isCompactMiniFloat {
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
                            .help("播放下一集 (N)")
                            .accessibilityLabel("播放下一集")
                        }

                        Spacer(minLength: isCompactMiniFloat ? 2 : 8)

                        // Right: Guaranteed Single-Line Direct Access Pills (`[B7-P1-01]` — NEVER wraps CJK text vertically!)
                        let tracksOpen = coordinator.isPlayerInspectorVisible && inspectorTab == .tracks
                        if !isCompactMiniFloat {
                            Button {
                                openInspector(on: .tracks)
                            } label: {
                                HStack(spacing: 5) {
                                    Image(systemName: "captions.bubble")
                                        .font(.system(size: 12, weight: .semibold))
                                    Text("音轨字幕")
                                        .font(.system(size: 12, weight: .semibold))
                                        .lineLimit(1)
                                }
                                .fixedSize(horizontal: true, vertical: false)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 11)
                                .frame(minHeight: 32)
                                .background(Color.white.opacity(tracksOpen ? 0.20 : 0.08), in: Capsule())
                                .overlay(
                                    Capsule().strokeBorder(
                                        tracksOpen ? Color.white.opacity(0.44) : Color.clear,
                                        lineWidth: 0.9
                                    )
                                )
                            }
                            .buttonStyle(.plain)
                            .fixedSize(horizontal: true, vertical: false)
                            .higTouchTarget(minWidth: 88, minHeight: ObsidianMetrics.minTouchTarget)
                            .help("切换音轨、ASS 字幕或挂载本地字幕")

                            if coordinator.nowPlayingItem?.kind == .series {
                                let epsOpen = coordinator.isPlayerInspectorVisible && inspectorTab == .episodes
                                Button {
                                    openInspector(on: .episodes)
                                } label: {
                                    HStack(spacing: 5) {
                                        Image(systemName: "list.bullet.rectangle")
                                            .font(.system(size: 12, weight: .semibold))
                                        Text("选集")
                                            .font(.system(size: 12, weight: .semibold))
                                            .lineLimit(1)
                                    }
                                    .fixedSize(horizontal: true, vertical: false)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 11)
                                    .frame(minHeight: 32)
                                    .background(Color.white.opacity(epsOpen ? 0.20 : 0.08), in: Capsule())
                                    .overlay(
                                        Capsule().strokeBorder(
                                            epsOpen ? Color.white.opacity(0.44) : Color.clear,
                                            lineWidth: 0.9
                                        )
                                    )
                                }
                                .buttonStyle(.plain)
                                .fixedSize(horizontal: true, vertical: false)
                                .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)
                                .help("分季选集")
                            }
                        } else {
                            Button {
                                coordinator.cycleSubtitleTrackWithToast()
                            } label: {
                                Image(systemName: "captions.bubble")
                                    .font(.system(size: 13.5, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .higTouchTarget()
                            }
                            .buttonStyle(.plain)
                            .help("快速切换字幕 (S)")
                        }

                        if let onToggleFullscreen {
                            Button(action: onToggleFullscreen) {
                                Image(systemName: "arrow.up.left.and.arrow.down.right")
                                    .font(.system(size: 14.5, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .higTouchTarget()
                            }
                            .buttonStyle(.plain)
                            .help("切换全屏 (F)")
                            .accessibilityLabel("切换全屏")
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
            contextualSkipAndNextRow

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
                    .accessibilityLabel("播放下一集")
                }

                Menu {
                    ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                        Button(String(format: "%.2gx 倍速", spd)) {
                            engine.setSpeed(spd)
                        }
                    }
                } label: {
                    Text(String(format: "%.2gx", engine.playbackSpeed))
                        .font(.system(size: 12, weight: .bold, design: .monospaced))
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
                .accessibilityValue(String(format: "%.2gx", engine.playbackSpeed))

                Spacer()

                let mTracksOpen = coordinator.isPlayerInspectorVisible && inspectorTab == .tracks
                Button {
                    openInspector(on: .tracks)
                } label: {
                    Label("音轨字幕", systemImage: "captions.bubble")
                        .font(.system(size: 12, weight: .semibold))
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

                if coordinator.nowPlayingItem?.kind == .series {
                    let mEpsOpen = coordinator.isPlayerInspectorVisible && inspectorTab == .episodes
                    Button {
                        openInspector(on: .episodes)
                    } label: {
                        Label("选集", systemImage: "list.bullet.rectangle")
                            .font(.system(size: 12, weight: .semibold))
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
                }

                if let onToggleFullscreen {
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
    private var contextualSkipAndNextRow: some View {
        HStack {
            let introStart = coordinator.nowPlayingEpisode?.introStartSec ?? coordinator.nowPlayingItem?.introStartSec ?? 0
            let introEnd = coordinator.nowPlayingEpisode?.introEndSec ?? coordinator.nowPlayingItem?.introEndSec ?? 0
            let isWithinIntroWindow = introEnd > introStart && displayedTimeSec >= introStart && displayedTimeSec < introEnd
            if isWithinIntroWindow && (!coordinator.hasSkippedIntroForCurrentSession || coordinator.autoSkipUndoneForCurrentSession) {
                Button {
                    coordinator.skipIntroWithUndo()
                } label: {
                    Label("跳过片头", systemImage: "forward.end.fill")
                        .font(.system(size: 12.5, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 14)
                        .frame(minHeight: 38)
                        .background(
                            Color(red: 14 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(0.84),
                            in: Capsule()
                        )
                        .overlay(Capsule().strokeBorder(Color.white.opacity(0.26), lineWidth: 0.9))
                        .shadow(color: Color.black.opacity(0.45), radius: 8, x: 0, y: 3)
                }
                .buttonStyle(.plain)
                .higTouchTarget(minWidth: 96, minHeight: ObsidianMetrics.minTouchTarget)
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
                            .font(.system(size: 12, weight: .bold))
                            .foregroundStyle(ObsidianPalette.ctaText)
                            .padding(.horizontal, 13)
                            .frame(minHeight: 36)
                            .background(ObsidianPalette.ctaFill, in: Capsule())
                    }
                    .obsidianPrimaryCTAButton()
                    .higTouchTarget(minWidth: 112, minHeight: ObsidianMetrics.minTouchTarget)

                    Button {
                        coordinator.cancelAutoNextCountdown()
                    } label: {
                        Text("看完片尾")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 11)
                            .frame(minHeight: 36)
                            .background(
                                Color(red: 14 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(0.84),
                                in: Capsule()
                            )
                            .overlay(Capsule().strokeBorder(Color.white.opacity(0.24), lineWidth: 0.8))
                    }
                    .obsidianGlassButton()
                    .higTouchTarget(minWidth: 74, minHeight: ObsidianMetrics.minTouchTarget)
                }
            } else if coordinator.nowPlayingItem?.kind == .series && isNearCreditsWindow && coordinator.canPlayNextEpisode {
                Button {
                    coordinator.triggerNextEpisode()
                } label: {
                    Label("下一集", systemImage: "forward.end.alt.fill")
                        .font(.system(size: 12.5, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 14)
                        .frame(minHeight: 38)
                        .background(
                            Color(red: 14 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(0.84),
                            in: Capsule()
                        )
                        .overlay(Capsule().strokeBorder(Color.white.opacity(0.24), lineWidth: 0.8))
                }
                .obsidianGlassButton()
                .higTouchTarget(minWidth: 84, minHeight: ObsidianMetrics.minTouchTarget)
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
                        .font(.system(size: 11.5, weight: .bold, design: .monospaced))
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
                HStack(spacing: 6) {
                    ForEach(availableTabs) { tab in
                        let selected = inspectorTab == tab
                        Button {
                            inspectorTab = tab
                        } label: {
                            Text(tab.rawValue)
                                .font(.system(size: 12, weight: selected ? .bold : .medium))
                                .foregroundStyle(selected ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                .lineLimit(1)
                                .minimumScaleFactor(0.80)
                                .padding(.horizontal, 6)
                                .frame(maxWidth: .infinity)
                                .frame(minHeight: 34)
                                .background(
                                    Color.white.opacity(selected ? 0.20 : 0.08),
                                    in: Capsule(style: .circular)
                                )
                                .overlay(
                                    Capsule(style: .circular).strokeBorder(
                                        selected ? Color.white.opacity(0.46) : Color.white.opacity(0.10),
                                        lineWidth: selected ? 0.95 : 0.6
                                    )
                                )
                        }
                        .buttonStyle(.plain)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .contentShape(Rectangle())
                        .accessibilityAddTraits(selected ? [.isButton, .isSelected] : .isButton)
                    }

                    Button {
                        coordinator.isPlayerInspectorVisible = false
                        scheduleHUDAutoHide()
                    } label: {
                        Image(systemName: "xmark")
                            .font(.system(size: 11.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .frame(width: 34, height: 34)
                            .background(Color.white.opacity(0.10), in: Circle())
                    }
                    .buttonStyle(.plain)
                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                    .contentShape(Rectangle())
                    .help("收起面板 (Esc)")
                    .accessibilityLabel("收起控制面板")
                }

                ScrollView(.vertical, showsIndicators: false) {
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
                    .padding(.bottom, 14)
                }
                .mask(
                    LinearGradient(
                        stops: [
                            .init(color: .black, location: 0.0),
                            .init(color: .black, location: 0.93),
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
                            .buttonStyle(.plain)
                            .fixedSize(horizontal: true, vertical: false)
                            .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                        }
                    }
                    .padding(.horizontal, 2)
                }

                let eps = item.seasons[coordinator.selectedDetailSeason] ?? []
                LazyVStack(alignment: .leading, spacing: 8) {
                ForEach(eps) { ep in
                    let isCurrent = coordinator.nowPlayingEpisode?.id == ep.id
                    Button {
                        Task { await coordinator.startPlayback(item: item, episode: ep) }
                    } label: {
                        HStack(spacing: 10) {
                            // 16:9 Mini Still Thumbnail inside floating drawer (crisp hairline border prevents snow edge bleed!)
                            FramaArtworkView(
                                artworkSource: ep.stillArtwork ?? item.backdropArtwork,
                                role: .backdrop,
                                authContext: coordinator.activeAuthContext,
                                expectedServerID: item.serverId,
                                fallbackTitle: ep.codeLabel
                            )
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
                                }
                                Text(ep.title)
                                    .font(.system(size: 12.5, weight: isCurrent ? .bold : .medium))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .lineLimit(1)
                            }
                            Spacer(minLength: 4)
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
                            isCurrent ? ObsidianPalette.accentGold.opacity(0.14) : Color.white.opacity(0.06),
                            in: RoundedRectangle(cornerRadius: 11, style: .continuous)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 11, style: .continuous)
                                .strokeBorder(isCurrent ? ObsidianPalette.accentGold.opacity(0.55) : Color.clear, lineWidth: 1.0)
                        )
                    }
                    .buttonStyle(.plain)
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
                        .buttonStyle(.plain)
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
                    Button {
                        isImportingLocalSubtitle = true
                    } label: {
                        Label("本地字幕…", systemImage: "doc.badge.plus")
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                    }
                    .buttonStyle(.plain)
                    .higTouchTarget(minWidth: 72, minHeight: ObsidianMetrics.minTouchTarget)

                    Button {
                        Task { await coordinator.searchOnlineSubtitles() }
                    } label: {
                        Text(coordinator.isSearchingRemoteSubtitles ? "检索中…" : "在线搜索")
                            .font(.system(size: 11.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.accentGold)
                    }
                    .buttonStyle(.plain)
                    .higTouchTarget(minWidth: 60, minHeight: ObsidianMetrics.minTouchTarget)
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
                .buttonStyle(.plain)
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
                    .buttonStyle(.plain)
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
                    .buttonStyle(.plain)
                }
            }

            // Subtitle Scale Slider (60% ~ 180%) + Dark Backdrop Box + Sync Offsets (All buttons >= 44pt target!)
            VStack(alignment: .leading, spacing: 8) {
                Text("字幕样式与时间轴校准")
                    .font(.system(size: 12, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)

                Toggle("字幕暗透底框", isOn: $coordinator.isSubtitleBackdropBoxEnabled)
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .toggleStyle(ObsidianSwitchToggleStyle())

                Toggle("小窗与竖屏仅显示主字幕", isOn: $coordinator.compactStageMainSubtitleOnly)
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .toggleStyle(ObsidianSwitchToggleStyle())

                HStack(spacing: 8) {
                    Text("字号 \(Int((engine.subtitleScale * 100).rounded()))%")
                        .font(.system(size: 12, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(width: 76, alignment: .leading)
                    Slider(
                        value: Binding(
                            get: { engine.subtitleScale },
                            set: { coordinator.updateSubtitleScalePreference($0) }
                        ),
                        in: 0.6...1.8,
                        step: 0.05
                    )
                    .tint(.white)
                    .accessibilityLabel("字幕字号缩放")
                    .accessibilityValue("\(Int((engine.subtitleScale * 100).rounded()))%")
                }

                if engine.isSelectedSubtitleExternalOrOverlay {
                    HStack(spacing: 5) {
                        Text(String(format: "字幕 %+.1fs", engine.subtitleDelaySec))
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        if abs(engine.subtitleDelaySec) >= 0.05 {
                            offsetPill("归零") { engine.setSubtitleDelay(seconds: 0) }
                        }
                        offsetPill("-0.1s") { engine.setSubtitleDelay(seconds: engine.subtitleDelaySec - 0.1) }
                        offsetPill("+0.1s") { engine.setSubtitleDelay(seconds: engine.subtitleDelaySec + 0.1) }
                    }
                } else {
                    Text("内封流字幕（外挂字幕支持时间轴微调）")
                        .font(.system(size: 11.5))
                        .foregroundStyle(ObsidianPalette.textMuted)
                }

                #if os(macOS)
                HStack(spacing: 5) {
                    Text("音频 \(engine.audioDelayMs)ms")
                        .font(.system(size: 12, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                    Spacer()
                    if engine.audioDelayMs != 0 {
                        offsetPill("归零") { engine.setAudioDelay(milliseconds: 0) }
                    }
                    offsetPill("-50ms") { engine.setAudioDelay(milliseconds: engine.audioDelayMs - 50) }
                    offsetPill("+50ms") { engine.setAudioDelay(milliseconds: engine.audioDelayMs + 50) }
                }
                #endif
            }
        }
    }

    private func offsetPill(_ label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label)
                .font(.system(size: 11.5, weight: .bold, design: .monospaced))
                .foregroundStyle(ObsidianPalette.textPrimary)
                .padding(.horizontal, 10)
                .frame(minHeight: 34)
                .background(Color.white.opacity(0.10), in: Capsule())
        }
        .buttonStyle(.plain)
        .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)
    }

    private var qualityAndDiagnosticsDrawerTab: some View {
        VStack(alignment: .leading, spacing: 12) {
            // 5-Column Equal-Width Speed Chips (Luminous Glass Active State!)
            VStack(alignment: .leading, spacing: 6) {
                Text("播放倍速")
                    .font(.system(size: 12, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)
                HStack(spacing: 5) {
                    ForEach([0.75, 1.0, 1.25, 1.5, 2.0], id: \.self) { spd in
                        let active = abs(engine.playbackSpeed - spd) < 0.01
                        Button {
                            engine.setSpeed(spd)
                        } label: {
                            Text(String(format: "%.2gx", spd))
                                .font(.system(size: 11.5, weight: active ? .bold : .medium, design: .monospaced))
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
                        }
                        .buttonStyle(.plain)
                        .higTouchTarget(minWidth: 46, minHeight: ObsidianMetrics.minTouchTarget)
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
                    }
                }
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
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                }
            }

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
                .buttonStyle(.plain)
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
                    }
                    .buttonStyle(.plain)
                    .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)
                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                }
            }

            // Sleep Timer Chips with Live Countdown Display
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text("睡眠定时")
                        .font(.system(size: 12, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textMuted)
                    Spacer()
                    if let remain = coordinator.sleepTimerRemainingSec {
                        Text("剩余 \(Self.formatTimecode(Double(remain)))")
                            .font(.system(size: 11.5, weight: .semibold, design: .monospaced))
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
                        }
                        .buttonStyle(.plain)
                        .higTouchTarget(minWidth: 46, minHeight: ObsidianMetrics.minTouchTarget)
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
                    }
                }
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
                        Button("关闭跳过") {
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: 0, outroDurationSec: 0) }
                        }
                        .obsidianGlassButton()
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .higTouchTarget(minWidth: 58, minHeight: ObsidianMetrics.minTouchTarget)
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text(currentIntroEnd > 0 ? "片头跳过：\(currentIntroEnd)s" : "片头跳过：未设置")
                                .font(.system(size: 11.5, weight: .medium, design: .monospaced))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Spacer()
                            Button("设为当前时间") {
                                let mark = max(5, min(360, engine.currentTimeSec.rounded()))
                                Task { await coordinator.updateCustomSkipDurations(introEndSec: mark, outroDurationSec: explicitOutroDur.map(Double.init)) }
                            }
                            .obsidianGlassButton()
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(ObsidianPalette.accentGold)
                            .padding(.horizontal, 10)
                            .frame(minHeight: 32)
                            .background(Color.white.opacity(0.10), in: Capsule())
                            .higTouchTarget(minWidth: 78, minHeight: ObsidianMetrics.minTouchTarget)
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
                                .font(.system(size: 11.5, weight: .medium, design: .monospaced))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Spacer()
                            Button("设为当前剩余") {
                                let remain = max(15, min(360, (effectiveDuration - engine.currentTimeSec).rounded()))
                                let introVal = currentIntroEnd > 0 ? Double(currentIntroEnd) : nil
                                Task { await coordinator.updateCustomSkipDurations(introEndSec: introVal, outroDurationSec: remain) }
                            }
                            .obsidianGlassButton()
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(ObsidianPalette.accentGold)
                            .padding(.horizontal, 10)
                            .frame(minHeight: 32)
                            .background(Color.white.opacity(0.10), in: Capsule())
                            .higTouchTarget(minWidth: 78, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        HStack(spacing: 6) {
                            ForEach([60, 90, 120], id: \.self) { sec in
                                let selected = explicitOutroDur.map { abs($0 - sec) <= 5 } ?? false
                                Button("\(sec)s") {
                                    let introVal = currentIntroEnd > 0 ? Double(currentIntroEnd) : nil
                                    Task { await coordinator.updateCustomSkipDurations(introEndSec: introVal, outroDurationSec: Double(sec)) }
                                }
                                .obsidianGlassButton()
                                .font(.system(size: 11, weight: selected ? .bold : .medium, design: .monospaced))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 10)
                                .frame(minHeight: 32)
                                .background(Color.white.opacity(selected ? 0.22 : 0.08), in: Capsule())
                                .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                                .accessibilityAddTraits(selected ? [.isButton, .isSelected] : [.isButton])
                            }
                            Spacer()
                        }
                    }
                }
            }

            // Clean Viewer-Friendly Stream Diagnostics (Zero Engineering Jargon!)
            let diag = engine.diagnostics
            VStack(alignment: .leading, spacing: 5) {
                Text("当前画面信息")
                    .font(.system(size: 11.5, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textSecondary)

                diagRow(
                    "画面规格",
                    diag.videoWidth > 0
                        ? "\(diag.videoWidth)×\(diag.videoHeight) · \(diag.videoCodec.uppercased())"
                        : (coordinator.nowPlayingSource?.resolutionBadge ?? "准备中")
                )
                diagRow(
                    "动态范围",
                    !diag.transferGamma.isEmpty
                        ? "\(diag.colorPrimaries.uppercased()) / \(diag.transferGamma.uppercased()) · \(diag.estimatedPeakNits) nits"
                        : (coordinator.nowPlayingSource?.dynamicRangeBadge ?? "标准动态范围")
                )
                let hwLower = diag.hardwareDecoder.lowercased()
                let friendlyHW: String = {
                    if hwLower.isEmpty || hwLower.contains("videotoolbox") {
                        return "Apple 硬件解码"
                    }
                    if hwLower == "no" || hwLower == "none" {
                        return "软件解码"
                    }
                    return diag.hardwareDecoder
                }()
                diagRow("硬件加速", friendlyHW)
                if diag.renderedFPS > 0 {
                    diagRow("实时帧率", String(format: "%.2f fps（丢帧 %lld）", diag.renderedFPS, diag.droppedFrames))
                }
            }
            .padding(10)
            .background(Color.black.opacity(0.32), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        }
    }

    private func diagRow(_ key: String, _ value: String) -> some View {
        HStack {
            Text(key)
                .font(.system(size: 11))
                .foregroundStyle(ObsidianPalette.textMuted)
            Spacer()
            Text(value)
                .font(.system(size: 11, weight: .medium, design: .monospaced))
                .foregroundStyle(ObsidianPalette.textPrimary)
                .lineLimit(1)
        }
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
        return Color.clear
            .contentShape(Rectangle())
            #if os(macOS)
            .background(
                MacPlayerScrollWheelCatcher(
                    excludeTrailingInspectorWidth: coordinator.isPlayerInspectorVisible ? (ObsidianMetrics.desktopInspectorWidth + 32) : 0,
                    onVerticalScroll: { deltaY in
                        guard !coordinator.isPlayerTouchLocked else { return }
                        let step = max(-8.0, min(8.0, Double(deltaY) * 1.4))
                        guard abs(step) >= 0.4 else { return }
                        let nextVol = min(100.0, max(0.0, engine.volumePercent + step))
                        engine.setVolume(nextVol)
                        flashGestureHUD(.volume, "音量 \(Int(nextVol.rounded()))%", progress: nextVol / 100.0)
                    },
                    onHorizontalScrub: { deltaSeconds, isCommit in
                        guard !coordinator.isPlayerTouchLocked, allowsHorizontalSwipeSeek else { return }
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
                        }
                    }
                )
            )
            .contextMenu {
                if !coordinator.isPlayerTouchLocked {
                    Button(engine.state.isActivePlaying ? "暂停 (Space)" : "播放 (Space)") {
                        _ = coordinator.handleSingleKeyShortcut("space")
                    }
                    Button("快退 10 秒 (←)") { _ = coordinator.handleSingleKeyShortcut("left") }
                    Button("快进 10 秒 (→)") { _ = coordinator.handleSingleKeyShortcut("right") }
                    Divider()
                    Button("切换音轨 (A)") { _ = coordinator.handleSingleKeyShortcut("a") }
                    Button("切换字幕 (S)") { _ = coordinator.handleSingleKeyShortcut("s") }
                    Menu("播放倍速") {
                        ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                            Button(String(format: "%.2gx 倍速", spd)) { engine.setSpeed(spd) }
                        }
                    }
                    Menu("画面比例") {
                        ForEach(FramaAspectMode.allCases) { mode in
                            Button(mode.label) { coordinator.updateAspectModePreference(mode) }
                        }
                    }
                    Divider()
                    Button(coordinator.isFloatOnTopEnabled ? "取消窗口置顶 (⌘⇧T)" : "保持窗口置顶 (⌘⇧T)") {
                        coordinator.isFloatOnTopEnabled.toggle()
                    }
                    Button(coordinator.isMiniPlayerModeEnabled ? "还原标准播放窗口 (⌘⇧M)" : "切换迷你悬浮小窗 (⌘⇧M)") {
                        coordinator.toggleMiniPlayerMode()
                    }
                    Button("保存无损画面截帧 (⌘S)") {
                        Task { await coordinator.captureCurrentFrameWithFeedback() }
                    }
                }
            }
            #endif
            .onTapGesture(count: 2) { location in
                guard !coordinator.isPlayerTouchLocked else { return }
                #if os(macOS)
                if !isMobileLandscapeStyle && !isCompactInline16x9 {
                    onToggleFullscreen?()
                    return
                }
                #endif
                let now = Date()
                let isRapidChain = now.timeIntervalSince(lastDoubleTapAt) < 0.75
                lastDoubleTapAt = now
                if location.x < size.width * 0.42 {
                    doubleTapAccumulatedSec = (isRapidChain && doubleTapAccumulatedSec < 0) ? (doubleTapAccumulatedSec - 10) : -10
                    engine.seekRelative(by: -10)
                    flashGestureHUD(.seekBackward, "快退 \(abs(doubleTapAccumulatedSec)) 秒")
                } else if location.x > size.width * 0.58 {
                    doubleTapAccumulatedSec = (isRapidChain && doubleTapAccumulatedSec > 0) ? (doubleTapAccumulatedSec + 10) : 10
                    engine.seekRelative(by: 10)
                    flashGestureHUD(.seekForward, "快进 \(doubleTapAccumulatedSec) 秒")
                } else {
                    doubleTapAccumulatedSec = 0
                    engine.togglePlayPause()
                }
                scheduleHUDAutoHide()
            }
            .onTapGesture(count: 1) {
                if didConsumeTemporaryHoldInPress {
                    didConsumeTemporaryHoldInPress = false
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
                    coordinator.isPlayerInspectorVisible = false
                } else {
                    coordinator.isPlayerPureCleanMode.toggle()
                }
                scheduleHUDAutoHide()
            }
            .simultaneousGesture(
                MagnificationGesture()
                    .onChanged { scale in
                        guard (isMobileLandscapeStyle || isCompactInline16x9), !coordinator.isPlayerTouchLocked, !pinchTriggeredInSession else { return }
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
                    }
            )
            // Unified `@GestureState`-tracked press + drag recognizer (`[C9-P1-01]`, `[C9-P1-03]`, `[A9-P1-06]`):
            // 1. Holding finger >= 340ms with < 10pt jitter sustains 2.0x indefinitely until finger lift or system cancel (NEVER auto-aborts at 360ms!).
            // 2. Sliding horizontally > 26pt even after 2.0x activates smoothly cancels 2.0x and hands off to horizontal scrub seek!
            // 3. System call/control-center cancellation resets `isSurfacePressOrDragLive = false`, cleaning up `isTemporaryHold2x` & `isScrubbing`!
            .simultaneousGesture(
                DragGesture(minimumDistance: 0)
                    .updating($isSurfacePressOrDragLive) { _, state, _ in
                        state = true
                    }
                    .onChanged { drag in
                        guard !coordinator.isPlayerTouchLocked else {
                            if isScrubbing { isScrubbing = false }
                            if engine.isTemporaryHold2x { engine.endTemporarySpeedHold() }
                            return
                        }
                        let dist = hypot(drag.translation.width, drag.translation.height)
                        if !dragStartedInSafeZone && activeGestureAxis == nil && hold2xTriggerTask == nil && dist < 4 {
                            guard isPointInsideGestureSafeZone(drag.startLocation, in: size, isCompactInline16x9: isCompactInline16x9) else {
                                return
                            }
                            dragStartedInSafeZone = true
                            didConsumeTemporaryHoldInPress = false
                            if !isScrubbing {
                                hold2xTriggerTask = Task { @MainActor in
                                    try? await Task.sleep(nanoseconds: 340_000_000)
                                    guard !Task.isCancelled,
                                          !coordinator.isPlayerTouchLocked,
                                          activeGestureAxis == nil,
                                          !isScrubbing
                                    else { return }
                                    didConsumeTemporaryHoldInPress = true
                                    engine.beginTemporarySpeedHold(2.0)
                                }
                            }
                        }

                        guard dragStartedInSafeZone else { return }

                        if dist > 10 {
                            hold2xTriggerTask?.cancel()
                            hold2xTriggerTask = nil
                        }
                        // Smooth handoff (`[A9-P1-06]`): if user already entered 2.0x hold and then slides horizontally > 26pt, cancel 2.0x and enter Seek!
                        if engine.isTemporaryHold2x {
                            if allowsHorizontalSwipeSeek && abs(drag.translation.width) > 26 && abs(drag.translation.width) > abs(drag.translation.height) * 1.2 {
                                engine.endTemporarySpeedHold()
                            } else {
                                return
                            }
                        }

                        guard allowsHorizontalSwipeSeek else { return }
                        if activeGestureAxis == nil && dist >= 16 {
                            engine.syncHardwareVolumeFromSystemIfNeeded()
                            dragStartBrightness = screenBrightness
                            dragStartVolume = engine.volumePercent
                            dragStartTimeSec = engine.currentTimeSec
                            if abs(drag.translation.width) > abs(drag.translation.height) * 1.15 {
                                activeGestureAxis = .horizontalSeek
                                isScrubbing = true
                                hudAutoHideTask?.cancel()
                            } else if isMobileLandscapeStyle {
                                activeGestureAxis = .verticalAdjust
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
                            engine.endTemporarySpeedHold()
                        }
                        let endedAxis = activeGestureAxis
                        activeGestureAxis = nil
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
                window?.toggleFullScreen(nil)
            } else {
                window?.performDrag(with: event)
            }
        }
    }
}

private struct MacPlayerScrollWheelCatcher: NSViewRepresentable {
    let excludeTrailingInspectorWidth: CGFloat
    let onVerticalScroll: (CGFloat) -> Void
    let onHorizontalScrub: (Double, Bool) -> Void

    func makeNSView(context: Context) -> ScrollCatcherNSView {
        let view = ScrollCatcherNSView()
        view.excludeTrailingWidth = excludeTrailingInspectorWidth
        view.onVerticalScroll = onVerticalScroll
        view.onHorizontalScrub = onHorizontalScrub
        return view
    }

    func updateNSView(_ nsView: ScrollCatcherNSView, context: Context) {
        nsView.excludeTrailingWidth = excludeTrailingInspectorWidth
        nsView.onVerticalScroll = onVerticalScroll
        nsView.onHorizontalScrub = onHorizontalScrub
    }

    final class ScrollCatcherNSView: NSView {
        var excludeTrailingWidth: CGFloat = 0
        var onVerticalScroll: ((CGFloat) -> Void)?
        var onHorizontalScrub: ((Double, Bool) -> Void)?
        private var scrollMonitor: Any?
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
            guard window != nil else { return }
            scrollMonitor = NSEvent.addLocalMonitorForEvents(matching: .scrollWheel) { [weak self] event in
                guard let self,
                      let win = self.window,
                      event.window === win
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
                    let physicalDeltaX = event.scrollingDeltaX * naturalSign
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
                // Normalize trackpad Natural Scrolling (`isDirectionInvertedFromDevice`) so pushing two fingers UP
                // ALWAYS increases volume and pulling two fingers DOWN ALWAYS decreases volume (`[A12-P1-03]`)!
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
        }
    }
}
#endif
