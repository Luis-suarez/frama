import Foundation
import FramaCoreKit
import FramaPlayerKit
import SwiftUI
import UniformTypeIdentifiers

// MARK: - iOS & iPadOS Adaptive Native Shell (402x874 Portrait / 874x402 Landscape / 1120x740 iPad Split)

public struct AdaptiveMobileExperienceView: View {
    private enum PortraitCompanionTab: String, CaseIterable, Identifiable {
        case episodes = "选集"
        case tracksAndSubtitles = "音轨字幕"
        case playbackSettings = "播放设置"
        case synopsis = "简介版本"

        var id: String { rawValue }
    }

    @ObservedObject public var coordinator: FramaAppCoordinator
    @ObservedObject private var engine: MpvMetalPlayerEngine
    public var simulatedSafeAreaInsets: EdgeInsets?
    public var onRequestCameraQRScan: (() -> Void)?
    public var onRequestLandscapeToggle: (() -> Void)?
    public var airPlayButtonBuilder: (() -> AnyView)?

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var iPadSidebarVisible = true
    @State private var hasAppliedInitialIPadSidebarWidthRule = false
    @State private var portraitCompanionTab: PortraitCompanionTab = .tracksAndSubtitles
    @State private var isImportingCompanionSubtitle = false
    @State private var isIPadPortraitCompanionEnabled = false
    private let explicitSidebarInitialPreference: Bool?

    public init(
        coordinator: FramaAppCoordinator,
        iPadSidebarInitiallyVisible: Bool? = nil,
        simulatedSafeAreaInsets: EdgeInsets? = nil,
        onRequestCameraQRScan: (() -> Void)? = nil,
        onRequestLandscapeToggle: (() -> Void)? = nil,
        airPlayButtonBuilder: (() -> AnyView)? = nil
    ) {
        self.coordinator = coordinator
        self._engine = ObservedObject(wrappedValue: coordinator.playerEngine)
        self.explicitSidebarInitialPreference = iPadSidebarInitiallyVisible
        self._iPadSidebarVisible = State(initialValue: iPadSidebarInitiallyVisible ?? true)
        self.simulatedSafeAreaInsets = simulatedSafeAreaInsets
        self.onRequestCameraQRScan = onRequestCameraQRScan
        self.onRequestLandscapeToggle = onRequestLandscapeToggle
        self.airPlayButtonBuilder = airPlayButtonBuilder
    }

    private func isPadIdiom(width: CGFloat, height: CGFloat) -> Bool {
        #if os(iOS)
        return UIDevice.current.userInterfaceIdiom == .pad
        #else
        return min(width, height) >= 660
        #endif
    }

    /// Always provides a working fullscreen orientation toggle on non-iPad iOS so the 44x44pt button is
    /// guaranteed present even when hosted inside standalone previews or unit-test windows (`[A-04]`).
    private func resolvedLandscapeToggle(isIPadDevice: Bool) -> (() -> Void)? {
        if isIPadDevice { return nil }
        if let custom = onRequestLandscapeToggle { return custom }
        #if os(iOS)
        return {
            guard let ws = UIApplication.shared.connectedScenes
                .compactMap({ $0 as? UIWindowScene })
                .first(where: { $0.activationState == .foregroundActive })
                ?? UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first
            else { return }
            let target: UIInterfaceOrientationMask = ws.interfaceOrientation.isLandscape ? .portrait : .landscapeRight
            ws.requestGeometryUpdate(.iOS(interfaceOrientations: target)) { _ in }
        }
        #else
        return nil
        #endif
    }

    public var body: some View {
        GeometryReader { geo in
            let w = geo.size.width
            let h = geo.size.height
            let isIPadDevice = isPadIdiom(width: w, height: h)
            let isIPadWide = isIPadDevice && w >= 720
            let isPhoneLandscape = !isIPadDevice && w > h
            let isIPadPortrait = isIPadDevice && h > w
            // Window-geometry aware fullscreen player (`[A-07, R11-A-P3-02]`):
            // iPad Slide Over narrow windows (< 660pt) OR iPad portrait when companion mode is toggled use 16:9 + companion!
            let isFullScreenEdgeToEdgePlayer = coordinator.isPresentingPlayer
                && ((w >= 660 || w > h) && !(isIPadPortrait && isIPadPortraitCompanionEnabled))
            let effectiveFullscreenToggle: (() -> Void)? = isIPadPortrait
                ? { isIPadPortraitCompanionEnabled.toggle() }
                : resolvedLandscapeToggle(isIPadDevice: isIPadDevice)
            let rawInsets = simulatedSafeAreaInsets ?? geo.safeAreaInsets
            let isOffscreenZeroSafeArea = (rawInsets.top == 0 && rawInsets.bottom == 0 && rawInsets.leading == 0 && rawInsets.trailing == 0)

            let resolvedTopSafeArea: CGFloat = isOffscreenZeroSafeArea
                ? (isIPadDevice ? 24 : (isPhoneLandscape ? 0 : 54))
                : rawInsets.top
            let resolvedBottomSafeArea: CGFloat = isOffscreenZeroSafeArea
                ? (isIPadDevice ? 18 : (isPhoneLandscape ? 20 : 26))
                : max(rawInsets.bottom, isPhoneLandscape ? 14 : 12)
            let resolvedLandscapeLead: CGFloat = isOffscreenZeroSafeArea
                ? 48
                : max(rawInsets.leading + 8, 20)
            let resolvedLandscapeTrail: CGFloat = isOffscreenZeroSafeArea
                ? 24
                : max(rawInsets.trailing + 8, 20)
            let symmetricStageHorizontal: CGFloat = isPhoneLandscape
                ? max(resolvedLandscapeLead, resolvedLandscapeTrail)
                : 24
            let playerTopSafeInset: CGFloat = isIPadDevice
                ? max(resolvedTopSafeArea, 28)
                : max(rawInsets.top, 12)

            ZStack(alignment: .top) {
                ObsidianPalette.bgDeep.ignoresSafeArea()

                if coordinator.isPresentingPlayer {
                    // Single structurally persistent CinemaPlayerContainerView across portrait 16:9 <-> landscape fullscreen!
                    // Eliminates black-frame video surface destruction, night-brightness rebound, and companion tab reset (`[A-P1-01]`)!
                    let videoHeight = max(216, round(w * 9.0 / 16.0))
                    let simulatedPortraitTopBar: CGFloat = (!isFullScreenEdgeToEdgePlayer && isOffscreenZeroSafeArea) ? resolvedTopSafeArea : 0
                    VStack(spacing: 0) {
                        if simulatedPortraitTopBar > 0 {
                            Color.black
                                .frame(height: simulatedPortraitTopBar)
                        }

                        CinemaPlayerContainerView(
                            coordinator: coordinator,
                            isMobileLandscapeStyle: isFullScreenEdgeToEdgePlayer,
                            isEmbeddedInline16x9: !isFullScreenEdgeToEdgePlayer,
                            topSafeInset: isFullScreenEdgeToEdgePlayer ? playerTopSafeInset : 8,
                            topBarLeadingInset: isFullScreenEdgeToEdgePlayer
                                ? (isPhoneLandscape ? symmetricStageHorizontal : 24)
                                : 10,
                            topBarTrailingSafeInset: isFullScreenEdgeToEdgePlayer
                                ? (isPhoneLandscape ? rawInsets.trailing : 0)
                                : 0,
                            leadingSafeInset: isFullScreenEdgeToEdgePlayer
                                ? (isPhoneLandscape ? resolvedLandscapeLead : 24)
                                : 10,
                            stageHorizontalInset: isFullScreenEdgeToEdgePlayer ? symmetricStageHorizontal : 10,
                            bottomSafeInset: isFullScreenEdgeToEdgePlayer ? resolvedBottomSafeArea : 6,
                            onToggleFullscreen: effectiveFullscreenToggle,
                            airPlayButtonBuilder: airPlayButtonBuilder
                        )
                        .id("frama-persistent-cinema-player-stage")
                        .frame(
                            width: isFullScreenEdgeToEdgePlayer ? nil : w,
                            height: isFullScreenEdgeToEdgePlayer ? nil : videoHeight
                        )
                        .frame(
                            maxWidth: isFullScreenEdgeToEdgePlayer ? .infinity : nil,
                            maxHeight: isFullScreenEdgeToEdgePlayer ? .infinity : nil
                        )
                        .clipped()

                        if !isFullScreenEdgeToEdgePlayer {
                            phonePortraitCompanionPanel(
                                width: w,
                                bottomSafeArea: resolvedBottomSafeArea
                            )
                        }
                    }
                    .ignoresSafeArea(edges: isFullScreenEdgeToEdgePlayer ? .all : .bottom)
                } else if isIPadWide {
                    iPadSplitExperience(width: w, topSafeArea: resolvedTopSafeArea)
                        .ignoresSafeArea(edges: .top)
                        .onAppear {
                            if !hasAppliedInitialIPadSidebarWidthRule {
                                hasAppliedInitialIPadSidebarWidthRule = true
                                if explicitSidebarInitialPreference == nil {
                                    // Collapse sidebar by default on portrait iPad (<960pt) to preserve full 820pt cinema width (`[A-07]`)
                                    iPadSidebarVisible = (w >= 960)
                                }
                            }
                        }
                        .onChange(of: w >= 960) { _, isLandscapeWide in
                            if explicitSidebarInitialPreference == nil {
                                iPadSidebarVisible = isLandscapeWide
                            }
                        }
                } else {
                    phoneCompactTabExperience(
                        topSafeArea: resolvedTopSafeArea,
                        bottomSafeArea: resolvedBottomSafeArea
                    )
                }

                if let banner = coordinator.toastBanner {
                    if isFullScreenEdgeToEdgePlayer {
                        HStack {
                            UndoToastOverlayView(
                                banner: banner,
                                onAction: { coordinator.triggerToastUndoAction() },
                                onDismiss: { coordinator.dismissToast() }
                            )
                            Spacer()
                        }
                        // Clear Dynamic Island landscape safe zone (`>= 64pt`) and top bar height (`>= 68pt`) (`[A7-P2-4]`)!
                        .padding(.leading, isPhoneLandscape ? max(resolvedLandscapeLead, 64) : 24)
                        .padding(.top, coordinator.isPlayerPureCleanMode ? max(20, playerTopSafeInset + 8) : max(68, playerTopSafeInset + 54))
                        .transition(reduceMotion ? .opacity : .move(edge: .top).combined(with: .opacity))
                    } else {
                        VStack {
                            Spacer()
                            UndoToastOverlayView(
                                banner: banner,
                                onAction: { coordinator.triggerToastUndoAction() },
                                onDismiss: { coordinator.dismissToast() }
                            )
                            .padding(.bottom, coordinator.isPresentingPlayer ? 24 : 90)
                        }
                        .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
                    }
                }
            }
            .animation(reduceMotion ? nil : .spring(response: 0.28, dampingFraction: 0.86), value: coordinator.toastBanner?.id)
            .onChange(of: isFullScreenEdgeToEdgePlayer) { wasFullScreen, isNowFullScreen in
                // Hand off open landscape drawer tab into Portrait Companion Tab and clear `isPlayerInspectorVisible`
                // so portrait 16:9 HUD auto-hides normally and NEVER swallows the first tap (`[A7-P1-1]`)!
                if wasFullScreen && !isNowFullScreen && coordinator.isPlayerInspectorVisible {
                    switch coordinator.activePlayerInspectorTab {
                    case .episodes:
                        if coordinator.nowPlayingItem?.kind == .series {
                            portraitCompanionTab = .episodes
                        }
                    case .tracks:
                        portraitCompanionTab = .tracksAndSubtitles
                    case .qualityAndDiagnostics:
                        portraitCompanionTab = .playbackSettings
                    }
                    coordinator.isPlayerInspectorVisible = false
                }
            }
            .onChange(of: coordinator.nowPlayingItem?.id, initial: true) { _, _ in
                if coordinator.isPresentingPlayer {
                    portraitCompanionTab = coordinator.nowPlayingItem?.kind == .series ? .episodes : .tracksAndSubtitles
                }
            }
            .onChange(of: coordinator.isPresentingPlayer) { _, presenting in
                if presenting {
                    portraitCompanionTab = coordinator.nowPlayingItem?.kind == .series ? .episodes : .tracksAndSubtitles
                } else {
                    isIPadPortraitCompanionEnabled = false
                }
            }
            .onChange(of: isImportingCompanionSubtitle) { _, open in
                coordinator.isLocalFilePickerPresented = open
            }
            #if os(iOS)
            .statusBarHidden(isFullScreenEdgeToEdgePlayer)
            .persistentSystemOverlays(isFullScreenEdgeToEdgePlayer ? .hidden : .automatic)
            #endif
        }
        .preferredColorScheme(.dark)
        .environment(\.framaControlFocusSink) { focused, token in
            coordinator.setInteractiveControlFocus(focused, token: token)
        }
        .environment(\.framaSliderFocusSink) { focused, token in
            coordinator.setSliderControlFocus(focused, token: token)
        }
        #if os(iOS)
        .background {
            // iPad Magic Keyboard & Hardware Keyboard Full Parity Shortcuts (`[A7-P1-06, CD-06]`)
            let canFireSingleKeys = coordinator.isPresentingPlayer
                && !coordinator.hasAnyModalPresented
                && !coordinator.isTextInputFocused
                && !coordinator.isInteractiveControlFocused
                && !TextInputFocusGuard.isEditingText(explicitFocusFlag: coordinator.isTextInputFocused)
            Group {
                Button("") {
                    guard !coordinator.isPresentingPlayer,
                          (!coordinator.hasAnyModalPresented || coordinator.isPresentingCommandPalette),
                          !TextInputFocusGuard.isEditingText(explicitFocusFlag: coordinator.isTextInputFocused)
                    else { return }
                    coordinator.isPresentingCommandPalette.toggle()
                }
                .keyboardShortcut("k", modifiers: [.command])
                .disabled(
                    coordinator.isPresentingPlayer
                        || (coordinator.hasAnyModalPresented && !coordinator.isPresentingCommandPalette)
                )

                Button("") { _ = coordinator.handleSingleKeyShortcut("space") }
                    .keyboardShortcut(.space, modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("left") }
                    .keyboardShortcut(.leftArrow, modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("right") }
                    .keyboardShortcut(.rightArrow, modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("up") }
                    .keyboardShortcut(.upArrow, modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("down") }
                    .keyboardShortcut(.downArrow, modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("m") }
                    .keyboardShortcut("m", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("h") }
                    .keyboardShortcut("h", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("[") }
                    .keyboardShortcut("[", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("]") }
                    .keyboardShortcut("]", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("0") }
                    .keyboardShortcut("0", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("a") }
                    .keyboardShortcut("a", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("s") }
                    .keyboardShortcut("s", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("z") }
                    .keyboardShortcut("z", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("x") }
                    .keyboardShortcut("x", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut(",") }
                    .keyboardShortcut(",", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut(".") }
                    .keyboardShortcut(".", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("n") }
                    .keyboardShortcut("n", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("p") }
                    .keyboardShortcut("p", modifiers: [])
                    .disabled(!canFireSingleKeys)

                Button("") { _ = coordinator.handleSingleKeyShortcut("tab") }
                    .keyboardShortcut(.tab, modifiers: [])
                    .disabled(!canFireSingleKeys || coordinator.isPlayerInspectorVisible)

                Button("") {
                    guard !coordinator.hasAnyModalPresented,
                          !TextInputFocusGuard.isEditingText(explicitFocusFlag: coordinator.isTextInputFocused)
                    else { return }
                    if coordinator.isPresentingPlayer && coordinator.isPlayerTouchLocked {
                        coordinator.emitTransientPlayerHUD(systemImage: "lock.fill", text: "屏幕已锁定，点击右上角锁头解锁")
                        return
                    }
                    if coordinator.isPlayerInspectorVisible {
                        coordinator.isPlayerInspectorVisible = false
                    } else if coordinator.isPresentingPlayer {
                        Task { await coordinator.stopAndClosePlayer() }
                    } else if coordinator.activeDetailItemID != nil {
                        coordinator.popDetailNavigation()
                    }
                }
                .keyboardShortcut(.escape, modifiers: [])
                .disabled(coordinator.hasAnyModalPresented || coordinator.isTextInputFocused)
            }
            .opacity(0)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
        #endif
        .fileImporter(
            isPresented: $isImportingCompanionSubtitle,
            allowedContentTypes: FramaSubtitleContentTypes.allowed,
            allowsMultipleSelection: false
        ) { result in
            if case .success(let urls) = result, let url = urls.first {
                coordinator.mountScopedLocalSubtitle(fileURL: url)
            }
        }
        .sheet(isPresented: $coordinator.isPresentingAddServer, onDismiss: {
            coordinator.flushPendingFollowUpModalIfNeeded()
        }) {
            AddServerSheetView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingRouteProbe, onDismiss: {
            coordinator.flushPendingFollowUpModalIfNeeded()
        }) {
            ServerRoutesSheetView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingTvPushWizard, onDismiss: {
            coordinator.flushPendingFollowUpModalIfNeeded()
        }) {
            TvPushAndConfigSyncView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingCommandPalette, onDismiss: {
            coordinator.flushPendingFollowUpModalIfNeeded()
        }) {
            SpotlightCommandPaletteView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingKidsExitPinPrompt, onDismiss: {
            coordinator.flushPendingFollowUpModalIfNeeded()
        }) {
            KidsParentalPinSheetView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingInitialParentalPinSetup, onDismiss: {
            coordinator.flushPendingFollowUpModalIfNeeded()
        }) {
            InitialParentalPinSetupSheetView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingChangeParentalPinSheet, onDismiss: {
            coordinator.flushPendingFollowUpModalIfNeeded()
        }) {
            ChangeParentalPinSheetView(coordinator: coordinator)
        }
        .sheet(item: $coordinator.activePersonFilmographyMember, onDismiss: {
            coordinator.dismissPersonFilmography()
        }) { member in
            PersonFilmographySheetView(coordinator: coordinator, member: member)
        }
        .alert("使用蜂窝移动网络播放原画？", isPresented: $coordinator.isPresentingCellularOriginalAlert) {
            Button("继续原画播放") {
                Task { await coordinator.confirmCellularOriginalPlayback() }
            }
            if coordinator.cellularAlertAllowsPowerSaving1080p {
                Button("改用 1080p 省流模式") {
                    Task { await coordinator.confirmCellularPowerSaving1080pPlayback() }
                }
            }
            Button("取消", role: .cancel) {
                coordinator.cancelPendingCellularPlayback()
            }
        } message: {
            Text(
                coordinator.cellularAlertAllowsPowerSaving1080p
                    ? "当前处于 5G / 移动蜂窝网络，原画直出可能较快消耗流量套餐。"
                    : "当前服务器未开启在线转码，无法压缩码率；继续播放将以原画直出，可能较快消耗流量套餐。"
            )
        }
    }

    // MARK: - iPhone Portrait Immersive Floating Glass Shell (Persistent Tab Scroll State + Live-Underlying Edge-Pop Detail `[A-P1-01]`)

    private func phoneCompactTabExperience(topSafeArea: CGFloat, bottomSafeArea: CGFloat) -> some View {
        let isShowingDetail = (coordinator.activeDetailItem != nil)
        let activeTab = coordinator.selectedSection
        let isLibraryTab = (activeTab == .movies || activeTab == .series || activeTab == .favorites)
        let prevTab = coordinator.previousSectionBeforeDownloads
        let isPrevLibrary = (prevTab == .movies || prevTab == .series || prevTab == .favorites)
        let libraryKind: CinemaMediaKind? = activeTab == .favorites ? nil : (activeTab == .series ? .series : .movie)

        return ZStack(alignment: .bottom) {
            // Persistent Root Tab Stage: keeps Home / Library / Search / Settings ScrollViews alive across
            // both Tab switches and Detail/Downloads push/pop so edge-swipe reveals the real previous page (`[A-P1-06]`)!
            ZStack(alignment: .bottom) {
                ZStack(alignment: .top) {
                    ZStack {
                        CinemaHomeView(coordinator: coordinator, isCompactMobile: true)
                            .opacity((activeTab == .home || (activeTab == .downloads && prevTab == .home)) ? 1 : 0)
                            .allowsHitTesting(activeTab == .home && !isShowingDetail)
                            .accessibilityHidden(activeTab != .home || isShowingDetail)

                        CinemaLibraryView(
                            coordinator: coordinator,
                            title: "媒体库",
                            kindFilter: libraryKind,
                            forceFavoritesOnly: activeTab == .favorites,
                            isCompactMobile: true,
                            topSafeClearance: topSafeArea + 8,
                            showsInlineCategoryMenu: false
                        )
                        .opacity((isLibraryTab || (activeTab == .downloads && isPrevLibrary)) ? 1 : 0)
                        .allowsHitTesting(isLibraryTab && !isShowingDetail)
                        .accessibilityHidden(!isLibraryTab || isShowingDetail)

                        CinemaSearchView(coordinator: coordinator, isCompactMobile: true, topSafeClearance: topSafeArea + 8)
                            .opacity((activeTab == .search || (activeTab == .downloads && prevTab == .search)) ? 1 : 0)
                            .allowsHitTesting(activeTab == .search && !isShowingDetail)
                            .accessibilityHidden(activeTab != .search || isShowingDetail)

                        MobileProfileAndSettingsView(
                            coordinator: coordinator,
                            onRequestCameraQRScan: onRequestCameraQRScan,
                            topSafeClearance: topSafeArea + 8
                        )
                        .opacity((activeTab == .profileAndSettings || (activeTab == .downloads && prevTab == .profileAndSettings)) ? 1 : 0)
                        .allowsHitTesting(activeTab == .profileAndSettings && !isShowingDetail)
                        .accessibilityHidden(activeTab != .profileAndSettings || isShowingDetail)

                        if activeTab == .downloads {
                            CinemaDownloadsView(coordinator: coordinator, isCompactMobile: true, topSafeClearance: topSafeArea + 8)
                                .background(ObsidianPalette.bgDeep)
                                .allowsHitTesting(!isShowingDetail)
                                .accessibilityHidden(isShowingDetail)
                        }
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)

                    // Top Status-Bar / Dynamic Island Soft Safety Mist
                    LinearGradient(
                        colors: [
                            ObsidianPalette.bgDeep.opacity(activeTab == .home ? 0.58 : 0.90),
                            ObsidianPalette.bgDeep.opacity(activeTab == .home ? 0.18 : 0.48),
                            Color.clear,
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .frame(height: topSafeArea + 14)
                    .allowsHitTesting(false)

                    // Floating Translucent Top Server Pill ONLY on Home Hero
                    if activeTab == .home {
                        mobileFloatingTopServerBar
                            .padding(.top, topSafeArea)
                    }
                }

                // Solid Home-Indicator Base + Soft Top Mist + Floating Liquid-Glass 4-Tab Bar (Zero text bleed below pill `[A8-P1-04]`)
                let tabHeight: CGFloat = dynamicTypeSize.isAccessibilitySize ? 72 : 60
                ZStack(alignment: .bottom) {
                    VStack(spacing: 0) {
                        LinearGradient(
                            stops: [
                                .init(color: Color.clear, location: 0.0),
                                .init(color: ObsidianPalette.bgDeep.opacity(0.76), location: 0.55),
                                .init(color: ObsidianPalette.bgDeep, location: 1.0),
                            ],
                            startPoint: .top,
                            endPoint: .bottom
                        )
                        .frame(height: 48)
                        ObsidianPalette.bgDeep
                            .frame(height: (tabHeight * 0.55) + bottomSafeArea)
                    }
                    .allowsHitTesting(false)

                    HStack(spacing: 4) {
                        mobileTabButton(section: .home, title: "首页", icon: "house")
                        mobileTabButton(section: .movies, title: "媒体库", icon: "square.grid.2x2")
                        mobileTabButton(section: .search, title: "搜索", icon: "magnifyingglass")
                        mobileTabButton(section: .profileAndSettings, title: "设置", icon: "gearshape")
                    }
                    .padding(.horizontal, 8)
                    .padding(.vertical, dynamicTypeSize.isAccessibilitySize ? 8 : 6)
                    .frame(maxWidth: 420)
                    .background(
                        Capsule()
                            .fill(.ultraThinMaterial)
                            .overlay(Capsule().fill(ObsidianPalette.bgElevated.opacity(0.88)))
                    )
                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                    .shadow(color: Color.black.opacity(0.45), radius: 18, x: 0, y: 8)
                    .padding(.horizontal, 16)
                    .padding(.bottom, bottomSafeArea)
                }
                .ignoresSafeArea(edges: .bottom)
            }
            .overlay(
                Color.black
                    .opacity(isShowingDetail ? 0.45 : 0.0)
                    .ignoresSafeArea()
                    .allowsHitTesting(false)
            )
            .accessibilityHidden(isShowingDetail)

            // Detail Page Layered Over Live Root Stage: smooth push/pop transition + live interactive edge-swipe back (`[A-P1-03]`)!
            if let detail = coordinator.activeDetailItem {
                CinemaMediaDetailView(
                    coordinator: coordinator,
                    item: detail,
                    isCompactMobile: true,
                    topSafeClearance: topSafeArea
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .transition(reduceMotion ? .opacity : .move(edge: .trailing))
                .zIndex(10)
            }

            // Global Floating PiP / Audio-Only Background Resume Bar: remains reachable even inside Detail pages (`[A9-P2-07, UX-10]`)!
            if coordinator.isMinimizedForActivePiP
                && (coordinator.pipController.isActive || coordinator.playerEngine.isAudioOnlyBackground)
                && !coordinator.isPresentingPlayer
            {
                let tabBarClearance: CGFloat = (dynamicTypeSize.isAccessibilitySize ? 72 : 60) + bottomSafeArea + 12
                activePiPResumeBar
                    .padding(.horizontal, 16)
                    .padding(.bottom, isShowingDetail ? max(16, bottomSafeArea + 8) : tabBarClearance)
                    .ignoresSafeArea(edges: .bottom)
                    .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
                    .zIndex(20)
            }
        }
        .animation(reduceMotion ? nil : .spring(response: 0.30, dampingFraction: 0.88), value: coordinator.activeDetailItemID)
        .ignoresSafeArea(edges: .top)
    }

    private var mobileFloatingTopServerBar: some View {
        HStack(spacing: 10) {
            if coordinator.isKidsModeActive {
                Button {
                    coordinator.requestExitKidsModeWithParentalGate()
                } label: {
                    HStack(spacing: 7) {
                        Image(systemName: "figure.and.child.holdinghands")
                            .font(.system(size: 12.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.watchedMint)
                        Text("\(coordinator.activeServer?.name ?? "合家欢片库") · 儿童保护")
                            .font(.system(size: 13, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .lineLimit(1)
                    }
                    .padding(.horizontal, 13)
                    .frame(minHeight: 36)
                    .background(
                        Capsule()
                            .fill(.ultraThinMaterial)
                            .overlay(Capsule().fill(Color.black.opacity(0.46)))
                    )
                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                    .higTouchTarget(minWidth: 136, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
                .accessibilityLabel("儿童模式保护中，轻点家长验证退出")
            } else {
                Menu {
                    ForEach(coordinator.servers) { srv in
                        Button {
                            Task { await coordinator.switchServer(to: srv.id) }
                        } label: {
                            HStack {
                                Text(Self.serverMenuDisplayLabel(srv))
                                if coordinator.activeServer?.id == srv.id {
                                    Image(systemName: "checkmark")
                                }
                            }
                        }
                    }
                    Divider()
                    Button("连接新的媒体服务器…") {
                        coordinator.isPresentingAddServer = true
                    }
                    Button("线路管理与延迟测速…") {
                        coordinator.openRouteManagement()
                    }
                } label: {
                    HStack(spacing: 7) {
                        Circle()
                            .fill(ObsidianPalette.serverDotColor(for: coordinator.activeServer?.serverKind ?? .emby))
                            .frame(width: 8, height: 8)
                        Text(coordinator.activeServer?.name ?? "选择媒体库")
                            .font(.system(size: 13.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .lineLimit(1)
                        if let ms = coordinator.activeServer?.latencyMs {
                            LatencySignalBarsView(latencyMs: ms)
                        }
                        Image(systemName: "chevron.down")
                            .font(.system(size: 10, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textSecondary)
                    }
                    .padding(.horizontal, 13)
                    .frame(minHeight: 36)
                    .background(
                        Capsule()
                            .fill(.ultraThinMaterial)
                            .overlay(Capsule().fill(Color.black.opacity(0.46)))
                    )
                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                    .higTouchTarget(minWidth: 136, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
            }

            Spacer()

            let cachedCount = coordinator.visibleDownloads.count
            if cachedCount > 0 || !coordinator.offlineManager.isNetworkReachable {
                Button {
                    coordinator.openDownloadsSection()
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: "arrow.down.circle.fill")
                            .font(.system(size: 13.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.watchedMint)
                        Text(cachedCount > 0 ? "离线 \(min(99, cachedCount))" : "离线库")
                            .font(.system(size: 12, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .monospacedDigit()
                    }
                    .padding(.horizontal, 11)
                    .frame(minHeight: 36)
                    .background(
                        Capsule()
                            .fill(.ultraThinMaterial)
                            .overlay(Capsule().fill(Color.black.opacity(0.44)))
                    )
                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                    .higTouchTarget(minWidth: 72, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
                .accessibilityLabel(cachedCount > 0 ? "打开离线缓存库，已有 \(cachedCount) 部影片" : "打开离线缓存库")
            }
        }
        .padding(.horizontal, 16)
    }

    private func mobileTabButton(section: FramaNavigationSection, title: String, icon: String) -> some View {
        let active = coordinator.selectedSection == section
            || (section == .movies && (coordinator.selectedSection == .series || coordinator.selectedSection == .favorites))
            || (section == .profileAndSettings && coordinator.selectedSection == .downloads && coordinator.previousSectionBeforeDownloads == .profileAndSettings)
            || (section == .home && coordinator.selectedSection == .downloads && coordinator.previousSectionBeforeDownloads == .home)
        return Button {
            coordinator.activeDetailItemID = nil
            if section == .search && coordinator.selectedSection == .search {
                // Re-tapping active Search tab summons keyboard immediately for one-handed ergonomics (`[R11-A-P2-04]`)!
                coordinator.requestFocusSearchField()
            } else if section == .movies {
                coordinator.selectedSection = coordinator.lastLibrarySubSection
            } else {
                coordinator.selectedSection = section
            }
        } label: {
            VStack(spacing: dynamicTypeSize.isAccessibilitySize ? 4 : 3) {
                Image(systemName: icon)
                    .font(.system(size: dynamicTypeSize.isAccessibilitySize ? 19 : 16, weight: active ? .bold : .medium))
                Text(title)
                    .obsidianFont(size: 10.5, weight: active ? .bold : .medium, maxScale: 1.38)
                    .lineLimit(1)
                    .minimumScaleFactor(0.85)
            }
            .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textMuted)
            .padding(.vertical, dynamicTypeSize.isAccessibilitySize ? 4 : 2)
            .frame(maxWidth: .infinity)
            .frame(minHeight: dynamicTypeSize.isAccessibilitySize ? 54 : ObsidianMetrics.minTouchTarget)
            .background(
                active ? Color.white.opacity(0.14) : Color.clear,
                in: Capsule()
            )
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
    }

    // MARK: - iPhone Portrait 16:9 Companion Panel (Mounted Beneath Structurally Persistent Player Stage `[A-P1-01]`)

    private func phonePortraitCompanionPanel(
        width: CGFloat,
        bottomSafeArea: CGFloat
    ) -> some View {
        // Companion panel below 16:9 video: Segmented Tabs work richly for BOTH Movies and Series!
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: 16) {
                if let item = coordinator.nowPlayingItem {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(item.title)
                            .obsidianFont(size: 18, weight: .bold, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .lineLimit(2)
                        HStack(spacing: 8) {
                            if let ep = coordinator.nowPlayingEpisode {
                                Text("\(ep.codeLabel) · \(ep.title)")
                                    .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textSecondary)
                                    .lineLimit(1)
                            } else {
                                let companionRatingSuffix = item.communityRating > 0.05 ? " · ★ \(String(format: "%.1f", item.communityRating))" : ""
                                Text("\(String(item.year)) · \(item.runtimeText)\(companionRatingSuffix)")
                                    .obsidianFont(size: 12.5, weight: .medium, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textMuted)
                            }
                        }
                    }

                        // Quick Companion Actions: Responsive on 375pt & Dynamic Type while equal-height on 402pt (`[B9-P1-01]`)!
                            let needsTrailingScrollFade = dynamicTypeSize.isAccessibilitySize || width < 390
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 7) {
                                    let bgAudio = engine.isAudioOnlyBackground
                                    Button {
                                        coordinator.setAudioOnlyBackgroundDramaMode(!bgAudio)
                                    } label: {
                                        Label(bgAudio ? "听剧中" : "后台听剧", systemImage: "headphones")
                                            .obsidianFont(size: 12.5, weight: bgAudio ? .bold : .semibold, maxScale: 1.2)
                                            .lineLimit(1)
                                            .fixedSize(horizontal: true, vertical: false)
                                            .foregroundStyle(bgAudio ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                                            .padding(.horizontal, 12)
                                            .frame(height: ObsidianMetrics.minTouchTarget)
                                            .background(bgAudio ? Color.white.opacity(0.16) : ObsidianPalette.bgElevated, in: Capsule())
                                            .overlay(
                                                Capsule().strokeBorder(
                                                    bgAudio ? ObsidianPalette.watchedMint.opacity(0.55) : ObsidianPalette.borderHairline,
                                                    lineWidth: bgAudio ? 0.9 : 0.7
                                                )
                                            )
                                    }
                                    .obsidianGlassButton()
                                    .accessibilityAddTraits(bgAudio ? [.isButton, .isSelected] : [.isButton])

                                    Button {
                                        coordinator.downloadToOfflineCache(item: item, episode: coordinator.nowPlayingEpisode)
                                    } label: {
                                        Label(item.kind == .series ? "缓存本集" : "离线缓存", systemImage: "arrow.down.circle")
                                            .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.2)
                                            .lineLimit(1)
                                            .fixedSize(horizontal: true, vertical: false)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                            .padding(.horizontal, 12)
                                            .frame(height: ObsidianMetrics.minTouchTarget)
                                            .background(ObsidianPalette.bgElevated, in: Capsule())
                                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                                    }
                                    .obsidianGlassButton()

                                    Button {
                                        coordinator.toggleFavorite(itemID: item.id)
                                    } label: {
                                        Image(systemName: item.isFavorite ? "heart.fill" : "heart")
                                            .font(.system(size: 15, weight: .semibold))
                                            .foregroundStyle(item.isFavorite ? ObsidianPalette.favoriteRose : ObsidianPalette.textPrimary)
                                            .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                            .background(ObsidianPalette.bgElevated, in: Circle())
                                            .overlay(
                                                Circle().strokeBorder(
                                                    item.isFavorite ? ObsidianPalette.favoriteRose.opacity(0.30) : ObsidianPalette.borderHairline,
                                                    lineWidth: 0.8
                                                )
                                            )
                                    }
                                    .obsidianGlassButton()
                                    .accessibilityLabel(item.isFavorite ? "取消收藏" : "加入收藏")

                                    if item.kind == .series {
                                        Spacer(minLength: 8)
                                        let hasPrev = coordinator.canPlayPreviousEpisode
                                        Button {
                                            coordinator.triggerPreviousEpisode()
                                        } label: {
                                            Image(systemName: "backward.end.fill")
                                                .font(.system(size: 13.5, weight: .semibold))
                                                .foregroundStyle(ObsidianPalette.textPrimary.opacity(hasPrev ? 1.0 : 0.36))
                                                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                                .background(ObsidianPalette.bgElevated, in: Circle())
                                                .overlay(Circle().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                                        }
                                        .obsidianGlassButton()
                                        .disabled(!hasPrev)
                                        .accessibilityLabel("上一集")

                                        let hasNext = coordinator.canPlayNextEpisode
                                        Button {
                                            coordinator.triggerNextEpisode()
                                        } label: {
                                            Image(systemName: "forward.end.fill")
                                                .font(.system(size: 13.5, weight: .semibold))
                                                .foregroundStyle(ObsidianPalette.textPrimary.opacity(hasNext ? 1.0 : 0.36))
                                                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                                .background(ObsidianPalette.bgElevated, in: Circle())
                                                .overlay(Circle().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                                        }
                                        .obsidianGlassButton()
                                        .disabled(!hasNext)
                                        .accessibilityLabel("下一集")
                                    }
                                }
                                .frame(minWidth: max(0, width - 32), alignment: .leading)
                                .padding(.trailing, needsTrailingScrollFade ? 18 : 0)
                            }
                            .overlay(alignment: .trailing) {
                                if needsTrailingScrollFade {
                                    LinearGradient(
                                        colors: [ObsidianPalette.bgDeep.opacity(0.0), ObsidianPalette.bgDeep],
                                        startPoint: .leading,
                                        endPoint: .trailing
                                    )
                                    .frame(width: 20)
                                    .allowsHitTesting(false)
                                }
                            }

                        // Native Apple Continuous-Well Segmented Companion Control (`[B-P2-2]`)!
                        let availableTabs: [PortraitCompanionTab] = item.kind == .series
                            ? [.episodes, .tracksAndSubtitles, .playbackSettings, .synopsis]
                            : [.tracksAndSubtitles, .playbackSettings, .synopsis]
                        let activeTab = availableTabs.contains(portraitCompanionTab) ? portraitCompanionTab : availableTabs[0]

                        HStack(spacing: 3) {
                            ForEach(availableTabs) { tab in
                                let selected = activeTab == tab
                                let tabLabel = (tab == .synopsis)
                                    ? (item.sources.count > 1 ? "简介与片源" : "简介")
                                    : tab.rawValue
                                Button {
                                    portraitCompanionTab = tab
                                } label: {
                                    Text(tabLabel)
                                        .obsidianFont(size: 12.5, weight: selected ? .bold : .medium, maxScale: 1.25)
                                        .foregroundStyle(selected ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                        .lineLimit(1)
                                        .minimumScaleFactor(0.80)
                                        .frame(maxWidth: .infinity)
                                        .frame(minHeight: 34)
                                        .background(
                                            selected ? Color.white.opacity(0.18) : Color.clear,
                                            in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                                        )
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                                .strokeBorder(
                                                    selected ? Color.white.opacity(0.28) : Color.clear,
                                                    lineWidth: 0.7
                                                )
                                        )
                                        .higTouchTarget(minWidth: 68, minHeight: ObsidianMetrics.minTouchTarget)
                                }
                                .obsidianGlassButton(cornerRadius: 8)
                                .accessibilityAddTraits(selected ? [.isButton, .isSelected] : .isButton)
                            }
                        }
                        .padding(3.5)
                        .background(
                            ObsidianPalette.bgElevated,
                            in: RoundedRectangle(cornerRadius: 11, style: .continuous)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 11, style: .continuous)
                                .strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7)
                        )

                        switch activeTab {
                        case .episodes:
                            portraitEpisodesCompanion(item: item)
                        case .tracksAndSubtitles:
                            portraitTracksAndSubtitlesCompanion
                        case .playbackSettings:
                            portraitPlaybackSettingsCompanion
                        case .synopsis:
                            portraitSynopsisAndSourcesCompanion(item: item)
                        }

                        Spacer(minLength: bottomSafeArea + 14)
                    }
                }
                .padding(16)
            }
            .background(ObsidianPalette.bgDeep)
    }

    private func portraitEpisodesCompanion(item: CinemaCatalogItem) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    ForEach(item.sortedSeasonNumbers, id: \.self) { sNum in
                        let active = coordinator.selectedDetailSeason == sNum
                        Button {
                            coordinator.selectSeason(sNum)
                        } label: {
                            Text(item.seasonDisplayTitle(for: sNum))
                                .font(.system(size: 12.5, weight: active ? .bold : .medium))
                                .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                .padding(.horizontal, 12)
                                .frame(minHeight: 36)
                                .background(active ? Color.white.opacity(0.16) : ObsidianPalette.bgElevated, in: Capsule(style: .circular))
                                .overlay(
                                    Capsule(style: .circular)
                                        .strokeBorder(active ? Color.white.opacity(0.38) : ObsidianPalette.borderHairline, lineWidth: active ? 0.9 : 0.7)
                                )
                                .higTouchTarget(minWidth: 58, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                    }
                }
            }

            let eps = item.seasons[coordinator.selectedDetailSeason] ?? []
            if coordinator.loadingSeasonNumber == coordinator.selectedDetailSeason && eps.isEmpty {
                HStack(spacing: 8) {
                    ProgressView().tint(ObsidianPalette.textSecondary)
                    Text("正在加载分集列表…")
                        .obsidianFont(size: 13, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textSecondary)
                }
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.vertical, 18)
            } else if let seasonErr = coordinator.seasonLoadErrorBySeason[coordinator.selectedDetailSeason], eps.isEmpty {
                VStack(spacing: 8) {
                    Text(seasonErr)
                        .obsidianFont(size: 12.5, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.dangerRose)
                        .multilineTextAlignment(.center)
                    Button {
                        coordinator.selectSeason(coordinator.selectedDetailSeason, forceReload: true)
                    } label: {
                        Text("重新加载分集")
                            .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 16)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgElevated, in: Capsule())
                            .contentShape(Capsule())
                    }
                    .obsidianGlassButton()
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 14)
            }
            LazyVStack(alignment: .leading, spacing: 8) {
            ForEach(eps) { ep in
                let current = coordinator.nowPlayingEpisode?.id == ep.id
                let epCached = coordinator.offlineManager.isDownloaded(
                    serverId: item.serverId,
                    itemId: item.id,
                    episodeId: ep.id,
                    profileId: coordinator.activeProfileID,
                    isKidsMode: coordinator.isKidsModeActive
                )
                HStack(spacing: 8) {
                    Button {
                        Task { await coordinator.startPlayback(item: item, episode: ep) }
                    } label: {
                        HStack(spacing: 10) {
                            ZStack(alignment: .bottomLeading) {
                                FramaArtworkView(
                                    artworkSource: ep.stillArtwork ?? item.backdropArtwork,
                                    role: .backdrop,
                                    authContext: coordinator.activeAuthContext,
                                    expectedServerID: item.serverId,
                                    fallbackTitle: ep.codeLabel
                                )
                                .frame(width: 84, height: 48)

                                if ep.progressFraction > 0.01 && !ep.isPlayed {
                                    LinearGradient(
                                        colors: [Color.clear, Color.black.opacity(0.68)],
                                        startPoint: .top,
                                        endPoint: .bottom
                                    )
                                    .frame(height: 14)
                                    .frame(maxHeight: .infinity, alignment: .bottom)

                                    GeometryReader { g in
                                        ZStack(alignment: .leading) {
                                            Rectangle().fill(Color.black.opacity(0.75))
                                            Rectangle().fill(ObsidianPalette.accentGold).frame(width: g.size.width * ep.progressFraction)
                                        }
                                    }
                                    .frame(height: 3.5)
                                    .frame(maxHeight: .infinity, alignment: .bottom)
                                }
                            }
                            .frame(width: 84, height: 48)
                            .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                            .overlay(
                                RoundedRectangle(cornerRadius: 7, style: .continuous)
                                    .strokeBorder(Color.white.opacity(0.14), lineWidth: 0.7)
                            )

                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 5) {
                                    Text(ep.codeLabel)
                                        .obsidianFont(size: 11.5, weight: .bold, design: .monospaced, maxScale: 1.15)
                                        .foregroundStyle(current ? ObsidianPalette.accentGold : ObsidianPalette.textSecondary)
                                    if ep.isPlayed {
                                        Image(systemName: "checkmark.circle.fill")
                                            .font(.system(size: 10.5))
                                            .foregroundStyle(ObsidianPalette.watchedMint)
                                    }
                                    if ep.durationSec >= 60 {
                                        Text("· \(Int((ep.durationSec / 60).rounded())) 分钟")
                                            .obsidianFont(size: 11, maxScale: 1.15)
                                            .monospacedDigit()
                                            .foregroundStyle(ObsidianPalette.textMuted)
                                    }
                                }
                                Text(ep.title)
                                    .obsidianFont(size: 13.5, weight: current ? .bold : .medium, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .lineLimit(1)
                            }
                            Spacer(minLength: 4)
                            if current {
                                Image(systemName: "waveform")
                                    .font(.system(size: 12, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.accentGold)
                            }
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)

                    Button {
                        coordinator.downloadToOfflineCache(item: item, episode: ep)
                    } label: {
                        Image(systemName: epCached ? "arrow.down.circle.fill" : "arrow.down.circle")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(epCached ? ObsidianPalette.watchedMint : ObsidianPalette.textSecondary)
                            .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(epCached ? "\(ep.codeLabel) 已缓存" : "缓存 \(ep.codeLabel)")
                }
                .padding(.leading, 8)
                .padding(.trailing, 4)
                .padding(.vertical, 6)
                .background(
                    current ? Color.white.opacity(0.14) : ObsidianPalette.bgElevated,
                    in: RoundedRectangle(cornerRadius: 11, style: .continuous)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 11, style: .continuous)
                        .strokeBorder(current ? Color.white.opacity(0.36) : ObsidianPalette.borderHairline, lineWidth: current ? 0.9 : 0.7)
                )
            }
            }
        }
    }

    private var portraitTracksAndSubtitlesCompanion: some View {
        return VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 6) {
                Text("音轨选择")
                    .font(.system(size: 12.5, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)

                let audios = engine.audioTracks
                if audios.isEmpty {
                    Text(coordinator.nowPlayingSource?.audioSummary ?? "原画主音轨")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 12)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget, alignment: .leading)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                } else {
                    ForEach(audios) { track in
                        let active = engine.selectedAudioTrackID == track.mpvTrackID
                        Button {
                            engine.selectAudioTrack(track.mpvTrackID)
                        } label: {
                            HStack {
                                Text("\(track.title) · \(track.subtitleSummary)")
                                    .font(.system(size: 13, weight: active ? .bold : .regular))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .lineLimit(1)
                                Spacer()
                                if active {
                                    Image(systemName: "checkmark")
                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                }
                            }
                            .padding(.horizontal, 12)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text("字幕与时间轴")
                        .font(.system(size: 12.5, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textMuted)
                    Spacer()
                    // Hide local file picker in Kids Mode so parent local & iCloud folders are never exposed (`[R11-CD-P1-04]`)!
                    if !coordinator.isKidsModeActive {
                        Button {
                            isImportingCompanionSubtitle = true
                        } label: {
                            Label("导入字幕", systemImage: "doc.badge.plus")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .higTouchTarget(minWidth: 74, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }

                    if coordinator.supportsOnlineSubtitleSearch && coordinator.canMutateActiveRemoteServer {
                        Button {
                            Task { await coordinator.searchOnlineSubtitles() }
                        } label: {
                            Text(coordinator.isSearchingRemoteSubtitles ? "检索中…" : "在线搜索")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.accentGold)
                                .higTouchTarget(minWidth: 68, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                }

                if !coordinator.supportsOnlineSubtitleSearch && !coordinator.isKidsModeActive {
                    Text("当前片源支持载入本地 .ass / .srt 外挂字幕")
                        .font(.system(size: 11.5))
                        .foregroundStyle(ObsidianPalette.textMuted)
                }

                Toggle("字幕暗透底框（强高光增强）", isOn: $coordinator.isSubtitleBackdropBoxEnabled)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .toggleStyle(ObsidianSwitchToggleStyle())
                    .padding(.horizontal, 12)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                Toggle("竖屏小窗仅显示主字幕", isOn: $coordinator.compactStageMainSubtitleOnly)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .toggleStyle(ObsidianSwitchToggleStyle())
                    .padding(.horizontal, 12)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                HStack(spacing: 8) {
                    Text("字号 \(Int((engine.subtitleScale * 100).rounded()))%")
                        .font(.system(size: 12.5))
                        .monospacedDigit()
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(width: 78, alignment: .leading)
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
                .padding(.horizontal, 12)
                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                if engine.isSelectedSubtitleExternalOrOverlay {
                    HStack(spacing: 6) {
                        Text(String(format: "字幕时间轴 %+.1fs", engine.subtitleDelaySec))
                            .font(.system(size: 12.5))
                            .monospacedDigit()
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        if abs(engine.subtitleDelaySec) >= 0.05 {
                            Button {
                                engine.setSubtitleDelay(seconds: 0)
                            } label: {
                                Text("归零")
                                    .font(.system(size: 11.5, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.accentGold)
                                    .padding(.horizontal, 10)
                                    .frame(minHeight: 34)
                                    .background(ObsidianPalette.bgCard, in: Capsule())
                                    .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                        }
                        Button {
                            engine.setSubtitleDelay(seconds: engine.subtitleDelaySec - 0.1)
                        } label: {
                            Text("-0.1s")
                                .font(.system(size: 12, weight: .bold, design: .monospaced))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 12)
                                .frame(minHeight: 34)
                                .background(ObsidianPalette.bgCard, in: Capsule())
                                .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()

                        Button {
                            engine.setSubtitleDelay(seconds: engine.subtitleDelaySec + 0.1)
                        } label: {
                            Text("+0.1s")
                                .font(.system(size: 12, weight: .bold, design: .monospaced))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 12)
                                .frame(minHeight: 34)
                                .background(ObsidianPalette.bgCard, in: Capsule())
                                .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                    .padding(.horizontal, 12)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                } else {
                    Text("当前为内封流字幕（外挂字幕支持时间轴微调）")
                        .font(.system(size: 12))
                        .foregroundStyle(ObsidianPalette.textMuted)
                        .padding(.horizontal, 12)
                        .frame(minHeight: 38, alignment: .leading)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                }

                HStack(spacing: 6) {
                    Text("音频同步 \(engine.audioDelayMs)ms")
                        .obsidianFont(size: 12.5, maxScale: 1.2)
                        .monospacedDigit()
                        .foregroundStyle(ObsidianPalette.textPrimary)
                    Spacer()
                    if engine.audioDelayMs != 0 {
                        Button {
                            engine.setAudioDelay(milliseconds: 0)
                        } label: {
                            Text("归零")
                                .obsidianFont(size: 11.5, weight: .bold, maxScale: 1.15)
                                .foregroundStyle(ObsidianPalette.accentGold)
                                .padding(.horizontal, 10)
                                .frame(minHeight: 34)
                                .background(ObsidianPalette.bgCard, in: Capsule())
                                .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                    Button {
                        engine.setAudioDelay(milliseconds: engine.audioDelayMs - 50)
                    } label: {
                        Text("-50ms")
                            .obsidianFont(size: 12, weight: .bold, design: .monospaced, maxScale: 1.15)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 34)
                            .background(ObsidianPalette.bgCard, in: Capsule())
                            .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    .obsidianGlassButton()

                    Button {
                        engine.setAudioDelay(milliseconds: engine.audioDelayMs + 50)
                    } label: {
                        Text("+50ms")
                            .obsidianFont(size: 12, weight: .bold, design: .monospaced, maxScale: 1.15)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 34)
                            .background(ObsidianPalette.bgCard, in: Capsule())
                            .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    .obsidianGlassButton()
                }
                .padding(.horizontal, 12)
                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                let subOffSelected = (engine.selectedSubtitleTrackID == 0)
                Button {
                    engine.selectSubtitleTrack(0)
                } label: {
                    HStack {
                        Text("关闭字幕")
                            .obsidianFont(size: 13, weight: subOffSelected ? .bold : .regular, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        if subOffSelected {
                            Image(systemName: "checkmark")
                                .foregroundStyle(ObsidianPalette.watchedMint)
                        }
                    }
                    .padding(.horizontal, 12)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(subOffSelected ? [.isButton, .isSelected] : [.isButton])

                ForEach(engine.subtitleTracks) { sub in
                    let active = engine.selectedSubtitleTrackID == sub.mpvTrackID
                    Button {
                        engine.selectSubtitleTrack(sub.mpvTrackID)
                    } label: {
                        HStack {
                            Text("\(sub.title) · \(sub.subtitleSummary)")
                                .font(.system(size: 13, weight: active ? .bold : .regular))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .lineLimit(1)
                            Spacer()
                            if active {
                                Image(systemName: "checkmark")
                                    .foregroundStyle(ObsidianPalette.watchedMint)
                            }
                        }
                        .padding(.horizontal, 12)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                }

                ForEach(coordinator.remoteSubtitleCandidates, id: \.id) { cand in
                    Button {
                        Task { await coordinator.downloadAndMountRemoteSubtitle(cand) }
                    } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "icloud.and.arrow.down")
                                .font(.system(size: 12.5))
                                .foregroundStyle(ObsidianPalette.watchedMint)
                            Text(cand.name)
                                .font(.system(size: 13))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .lineLimit(1)
                            Spacer()
                            Text("挂载")
                                .font(.system(size: 11.5, weight: .bold))
                                .foregroundStyle(ObsidianPalette.accentGold)
                        }
                        .padding(.horizontal, 12)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private var portraitPlaybackSettingsCompanion: some View {
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 6) {
                Text("播放倍速")
                    .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textMuted)
                let speedCols = Array(repeating: GridItem(.flexible(), spacing: 6), count: 4)
                LazyVGrid(columns: speedCols, spacing: 6) {
                    ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                        let active = abs(engine.playbackSpeed - spd) < 0.01
                        Button {
                            engine.setSpeed(spd)
                        } label: {
                            Text(String(format: "%.2gx", spd))
                                .obsidianFont(size: 12, weight: active ? .bold : .medium, design: .monospaced, maxScale: 1.15)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(maxWidth: .infinity)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(
                                    active ? Color.white.opacity(0.18) : ObsidianPalette.bgElevated,
                                    in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                                )
                                .overlay(
                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                        .strokeBorder(active ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline, lineWidth: active ? 0.9 : 0.7)
                                )
                        }
                        .obsidianGlassButton(cornerRadius: 10)
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                Text("画面比例")
                    .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textMuted)
                HStack(spacing: 6) {
                    ForEach(FramaAspectMode.allCases) { aspect in
                        let active = engine.aspectMode == aspect
                        Button {
                            coordinator.updateAspectModePreference(aspect)
                        } label: {
                            Text(aspect.label)
                                .obsidianFont(size: 12, weight: active ? .bold : .medium, maxScale: 1.15)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(maxWidth: .infinity)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(
                                    active ? Color.white.opacity(0.18) : ObsidianPalette.bgElevated,
                                    in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                                )
                                .overlay(
                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                        .strokeBorder(active ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline, lineWidth: active ? 0.9 : 0.7)
                                )
                        }
                        .obsidianGlassButton()
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                    }
                }
            }

            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text("睡眠定时")
                        .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textMuted)
                    Spacer()
                    if let remain = coordinator.sleepTimerRemainingSec {
                        Text("剩余 \(CinemaPlayerContainerView.formatTimecode(Double(remain)))")
                            .font(.system(size: 11.5, weight: .semibold))
                            .monospacedDigit()
                            .foregroundStyle(ObsidianPalette.watchedMint)
                    }
                }
                HStack(spacing: 6) {
                    ForEach(SleepTimerPreset.allCases) { preset in
                        let active = coordinator.sleepTimerPreset == preset
                        Button {
                            coordinator.sleepTimerPreset = preset
                        } label: {
                            Text(preset.compactChipTitle(for: coordinator.nowPlayingItem?.kind))
                                .obsidianFont(size: 11.5, weight: active ? .bold : .medium, maxScale: 1.15)
                                .lineLimit(1)
                                .minimumScaleFactor(0.80)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(maxWidth: .infinity)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(
                                    active ? Color.white.opacity(0.18) : ObsidianPalette.bgElevated,
                                    in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                                )
                                .overlay(
                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                        .strokeBorder(active ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline, lineWidth: active ? 0.9 : 0.7)
                                )
                        }
                        .obsidianGlassButton()
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                    }
                }
            }

            // Chapters list in Portrait Companion Player (`[A9-P1-04]` — 100% parity with Landscape Drawer!)
            if !engine.chapters.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    Text("影片章节")
                        .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textMuted)
                    ForEach(engine.chapters) { chapter in
                        Button {
                            engine.seek(to: chapter.timeSec, userInitiated: true)
                        } label: {
                            HStack {
                                Text(chapter.title)
                                    .obsidianFont(size: 12.5, weight: .medium, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .lineLimit(1)
                                Spacer()
                                Text(CinemaPlayerContainerView.formatTimecode(chapter.timeSec))
                                    .font(.system(size: 11.5, design: .monospaced))
                                    .foregroundStyle(ObsidianPalette.textSecondary)
                            }
                            .padding(.horizontal, 12)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        }
                        .obsidianRowButton()
                    }
                }
            }

            if coordinator.nowPlayingItem?.kind == .series {
                let effectiveDur = max(engine.durationSec, coordinator.nowPlayingEpisode?.durationSec ?? coordinator.nowPlayingItem?.durationSec ?? 1800)
                let currentIntroEnd = Int((coordinator.nowPlayingEpisode?.introEndSec ?? coordinator.nowPlayingItem?.introEndSec ?? 0).rounded())
                let explicitCredits = coordinator.nowPlayingEpisode?.creditsStartSec ?? coordinator.nowPlayingItem?.creditsStartSec
                let explicitOutro: Int? = explicitCredits.map { max(0, Int((effectiveDur - $0).rounded())) }
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        Text("片头 / 片尾跳过（本剧记忆）")
                            .font(.system(size: 12.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textMuted)
                        Spacer()
                        Button {
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: 0, outroDurationSec: 0) }
                        } label: {
                            Text("关闭跳过")
                                .font(.system(size: 11.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textSecondary)
                                .higTouchTarget(minWidth: 58, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                    HStack(spacing: 6) {
                        Text(currentIntroEnd > 0 ? "片头 \(currentIntroEnd)s" : "片头未设")
                            .font(.system(size: 12))
                            .monospacedDigit()
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        if currentIntroEnd >= 15 {
                            Button {
                                let next = Double(max(0, currentIntroEnd - 15))
                                Task { await coordinator.updateCustomSkipDurations(introEndSec: next, outroDurationSec: explicitOutro.map(Double.init)) }
                            } label: {
                                Text("-15s")
                                    .font(.system(size: 11.5, weight: .bold, design: .monospaced))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 10)
                                    .frame(minHeight: 34)
                                    .background(ObsidianPalette.bgElevated, in: Capsule())
                                    .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                        }
                        Button {
                            let mark = max(5, min(360, engine.currentTimeSec.rounded()))
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: mark, outroDurationSec: explicitOutro.map(Double.init)) }
                        } label: {
                            Text("设为当前时间")
                                .font(.system(size: 11.5, weight: .bold))
                                .foregroundStyle(ObsidianPalette.accentGold)
                                .padding(.horizontal, 10)
                                .frame(minHeight: 34)
                                .background(ObsidianPalette.bgElevated, in: Capsule())
                                .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()

                        Button {
                            let next = Double(min(360, max(15, currentIntroEnd + 15)))
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: next, outroDurationSec: explicitOutro.map(Double.init)) }
                        } label: {
                            Text("+15s")
                                .font(.system(size: 11.5, weight: .bold, design: .monospaced))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 10)
                                .frame(minHeight: 34)
                                .background(ObsidianPalette.bgElevated, in: Capsule())
                                .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                    HStack(spacing: 6) {
                        Text(explicitOutro.map { $0 > 0 ? "片尾 \($0)s" : "片尾关闭" } ?? "片尾未设")
                            .font(.system(size: 12))
                            .monospacedDigit()
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        Button {
                            let remain = max(5, min(360, (effectiveDur - engine.currentTimeSec).rounded()))
                            let introVal = currentIntroEnd > 0 ? Double(currentIntroEnd) : nil
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: introVal, outroDurationSec: remain) }
                        } label: {
                            Text("设为当前剩余")
                                .font(.system(size: 11.5, weight: .bold))
                                .foregroundStyle(ObsidianPalette.accentGold)
                                .padding(.horizontal, 10)
                                .frame(minHeight: 34)
                                .background(ObsidianPalette.bgElevated, in: Capsule())
                                .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()

                        ForEach([60, 90, 120], id: \.self) { sec in
                            let selected = explicitOutro.map { abs($0 - sec) <= 5 } ?? false
                            Button {
                                let introVal = currentIntroEnd > 0 ? Double(currentIntroEnd) : nil
                                Task { await coordinator.updateCustomSkipDurations(introEndSec: introVal, outroDurationSec: Double(sec)) }
                            } label: {
                                Text("\(sec)s")
                                    .font(.system(size: 11.5, weight: selected ? .bold : .medium, design: .monospaced))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 10)
                                    .frame(minHeight: 34)
                                    .background(selected ? Color.white.opacity(0.20) : ObsidianPalette.bgElevated, in: Capsule())
                                    .higTouchTarget(minWidth: 46, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                            .accessibilityAddTraits(selected ? [.isButton, .isSelected] : [.isButton])
                        }
                    }
                }
            }

            let diag = engine.diagnostics
            VStack(alignment: .leading, spacing: 6) {
                Text("当前画面规格")
                    .font(.system(size: 12, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)
                HStack {
                    Text(diag.videoWidth > 0 ? "\(diag.videoWidth)×\(diag.videoHeight) · \(diag.videoCodec.uppercased())" : (coordinator.nowPlayingSource?.resolutionBadge ?? "硬件直通"))
                        .font(.system(size: 12, weight: .medium, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                    Spacer()
                    Text(!diag.transferGamma.isEmpty ? diag.transferGamma.uppercased() : (coordinator.nowPlayingSource?.dynamicRangeBadge ?? "HDR / SDR"))
                        .font(.system(size: 11.5, weight: .semibold, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.accentGold)
                }
                .padding(.horizontal, 12)
                .frame(minHeight: 40)
                .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            }
        }
    }

    private func portraitSynopsisAndSourcesCompanion(item: CinemaCatalogItem) -> some View {
        return VStack(alignment: .leading, spacing: 14) {
            if item.sources.count > 1 {
                Text("切换片源版本")
                    .font(.system(size: 12.5, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)
                ForEach(item.sources) { src in
                    let active = coordinator.nowPlayingSource?.id == src.id
                    Button {
                        Task { await coordinator.switchMediaSourceDuringPlayback(src) }
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(src.label)
                                    .font(.system(size: 13, weight: active ? .bold : .medium))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                Text("\(src.resolutionBadge) · \(src.audioSummary)")
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(ObsidianPalette.textMuted)
                            }
                            Spacer()
                            if active {
                                Image(systemName: "checkmark.circle.fill")
                                    .foregroundStyle(ObsidianPalette.watchedMint)
                            }
                        }
                        .padding(12)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 11, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }
            }

            Text("剧情简介")
                .obsidianFont(size: 12.5, weight: .bold, relativeTo: .footnote, maxScale: 1.75)
                .foregroundStyle(ObsidianPalette.textMuted)
            Text(item.overview.isEmpty ? "暂无剧情简介" : item.overview)
                .obsidianFont(size: 13.5, relativeTo: .body, maxScale: 1.85)
                .lineSpacing(4)
                .foregroundStyle(ObsidianPalette.textSecondary)
        }
    }

    private static func serverMenuDisplayLabel(_ srv: CinemaServerDescriptor) -> String {
        let user = srv.username.trimmingCharacters(in: .whitespacesAndNewlines)
        let kind = ObsidianPalette.serverKindDisplayName(srv.serverKind)
        if !user.isEmpty && user.lowercased() != "plex_oauth" {
            return "\(srv.name) (\(kind) · \(user))"
        }
        return "\(srv.name) (\(kind))"
    }

    // MARK: - iPad Pro 13" / Stage Manager Split Sidebar Shell (Status-Bar Safe Top + Space Switcher + Scrollable Middle!)

    private func iPadSplitExperience(width: CGFloat, topSafeArea: CGFloat) -> some View {
        // On portrait / 2/3 iPad Split View (`width < 960`), present sidebar as an overlay drawer with dimmed backdrop
        // so opening navigation NEVER squeezes Detail or Library content (`[A-R2-P2-4]`)!
        let useOverlayDrawer = (width < 960)
        return ZStack(alignment: .leading) {
            HStack(spacing: 0) {
                if iPadSidebarVisible && !useOverlayDrawer {
                    iPadSidebarPanel(topSafeArea: topSafeArea, autoCollapseOnSelect: false)
                }
                iPadContentDetailStage(
                    viewportWidth: width,
                    topSafeArea: topSafeArea,
                    sidebarDockedVisible: iPadSidebarVisible && !useOverlayDrawer
                )
            }

            if iPadSidebarVisible && useOverlayDrawer {
                Color.black.opacity(0.48)
                    .ignoresSafeArea()
                    .onTapGesture {
                        if reduceMotion {
                            iPadSidebarVisible = false
                        } else {
                            withAnimation(.spring(response: 0.25, dampingFraction: 0.88)) {
                                iPadSidebarVisible = false
                            }
                        }
                    }
                    .transition(.opacity)

                iPadSidebarPanel(topSafeArea: topSafeArea, autoCollapseOnSelect: true)
                    .shadow(color: Color.black.opacity(0.55), radius: 22, x: 8, y: 0)
                    .transition(reduceMotion ? .opacity : .move(edge: .leading))
            }

            // Mirror iPhone condition so iPad Audio-Only Background Drama playback ALWAYS exposes the restore/stop bar (`[R13-A-P1-01]`)!
            if coordinator.isMinimizedForActivePiP
                && (coordinator.pipController.isActive || coordinator.playerEngine.isAudioOnlyBackground)
                && !coordinator.isPresentingPlayer
            {
                VStack {
                    Spacer()
                    activePiPResumeBar
                        .frame(maxWidth: 420)
                        .padding(.horizontal, 24)
                        .padding(.bottom, 22)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .zIndex(20)
            }
        }
    }

    private var activePiPResumeBar: some View {
        HStack(spacing: 10) {
            Button {
                coordinator.restorePlayerFromPictureInPicture()
            } label: {
                let isAudioOnly = coordinator.playerEngine.isAudioOnlyBackground && !coordinator.pipController.isActive
                HStack(spacing: 8) {
                    Image(systemName: isAudioOnly ? "headphones" : "pip.fill")
                        .font(.system(size: 13.5, weight: .semibold))
                        .foregroundStyle(isAudioOnly ? ObsidianPalette.watchedMint : ObsidianPalette.accentGold)
                    Text("\(isAudioOnly ? "后台听剧中" : "画中画播放中") · \(coordinator.nowPlayingItem?.title ?? "正在播放")")
                        .obsidianFont(size: 13, weight: .semibold, maxScale: 1.15)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .lineLimit(1)
                    Spacer(minLength: 4)
                    Text("恢复")
                        .obsidianFont(size: 12, weight: .bold, maxScale: 1.15)
                        .foregroundStyle(isAudioOnly ? ObsidianPalette.watchedMint : ObsidianPalette.accentGold)
                }
                .padding(.leading, 14)
                .padding(.trailing, 8)
                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                .contentShape(Rectangle())
            }
            .obsidianGlassButton()

            Button {
                Task { await coordinator.stopAndClosePlayer() }
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 11.5, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
            }
            .obsidianGlassButton()
            .accessibilityLabel("停止播放")
        }
        .background(
            Capsule()
                .fill(.ultraThinMaterial)
                .overlay(Capsule().fill(ObsidianPalette.bgElevated.opacity(0.90)))
        )
        .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
        .shadow(color: Color.black.opacity(0.45), radius: 16, x: 0, y: 6)
    }

    private func iPadSidebarPanel(topSafeArea: CGFloat, autoCollapseOnSelect: Bool) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 10) {
                FramaBrandMark(size: 28)
                VStack(alignment: .leading, spacing: 1) {
                    Text("Frama 帧影")
                        .obsidianFont(size: 16.5, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                    Text(coordinator.isKidsModeActive ? "儿童模式保护中" : "私人影院")
                        .obsidianFont(size: 11, maxScale: 1.18)
                        .foregroundStyle(coordinator.isKidsModeActive ? ObsidianPalette.watchedMint : ObsidianPalette.textMuted)
                }
                Spacer()
                Button {
                    if reduceMotion {
                        iPadSidebarVisible = false
                    } else {
                        withAnimation(.spring(response: 0.26, dampingFraction: 0.85)) {
                            iPadSidebarVisible = false
                        }
                    }
                } label: {
                    Image(systemName: "sidebar.left")
                        .font(.system(size: 15))
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .higTouchTarget()
                }
                .buttonStyle(.plain)
                .accessibilityLabel("收起侧边栏")
            }
            .padding(.top, max(topSafeArea, 18))

            // Scrollable Navigation & Server List guarantees bottom buttons NEVER overflow 740pt height!
            ScrollView(.vertical, showsIndicators: false) {
                VStack(alignment: .leading, spacing: 6) {
                    ForEach([
                        FramaNavigationSection.home,
                        .movies,
                        .series,
                        .favorites,
                        .downloads,
                        .search,
                    ]) { sec in
                        let selected = coordinator.selectedSection == sec && coordinator.activeDetailItem == nil
                        Button {
                            coordinator.activeDetailItemID = nil
                            coordinator.selectedSection = sec
                            if autoCollapseOnSelect { iPadSidebarVisible = false }
                        } label: {
                            HStack(spacing: 10) {
                                Image(systemName: sec == .favorites && selected ? "heart.fill" : sec.systemImage)
                                    .font(.system(size: 14.5, weight: .semibold))
                                    .foregroundStyle(sec == .favorites && selected ? ObsidianPalette.favoriteRose : ObsidianPalette.textPrimary)
                                    .frame(width: 22)
                                Text(sec.title)
                                    .obsidianFont(size: 14, weight: selected ? .bold : .medium, maxScale: 1.2)
                                    .foregroundStyle(selected ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                Spacer()
                            }
                            .padding(.horizontal, 12)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(
                                selected ? Color.white.opacity(0.12) : Color.clear,
                                in: RoundedRectangle(cornerRadius: 11, style: .continuous)
                            )
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(selected ? [.isButton, .isSelected] : [.isButton])
                    }

                            if !coordinator.isKidsModeActive {
                                Divider()
                                    .overlay(ObsidianPalette.borderHairline)
                                    .padding(.vertical, 6)

                                Text("媒体服务器")
                                    .font(.system(size: 11.5, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.textMuted)
                                    .padding(.horizontal, 8)

                                ForEach(coordinator.servers) { srv in
                                    let active = coordinator.activeServer?.id == srv.id
                                    Button {
                                        if active {
                                            coordinator.openRouteManagement(for: srv.id)
                                        } else {
                                            Task { await coordinator.switchServer(to: srv.id) }
                                        }
                                    } label: {
                                        HStack(spacing: 8) {
                                            Circle()
                                                .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                                .frame(width: 8, height: 8)
                                            Text(srv.name)
                                                .font(.system(size: 13, weight: active ? .semibold : .regular))
                                                .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                                .lineLimit(1)
                                            Spacer()
                                            LatencySignalBarsView(latencyMs: srv.latencyMs)
                                        }
                                        .padding(.horizontal, 10)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(active ? Color.white.opacity(0.09) : Color.clear, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                                    }
                                    .buttonStyle(.plain)
                                    .contextMenu {
                                        Button("线路管理与延迟测速…") {
                                            coordinator.openRouteManagement(for: srv.id)
                                        }
                                        Button("推送该服务器至客厅电视…") {
                                            coordinator.openTvPushWizard(for: srv.id)
                                        }
                                    }
                                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                                }
                            } else {
                                Divider()
                                    .overlay(ObsidianPalette.borderHairline)
                                    .padding(.vertical, 6)

                                VStack(alignment: .leading, spacing: 8) {
                                    Label("家长保护已锁定媒体源", systemImage: "lock.shield")
                                        .font(.system(size: 12, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                    Text("仅可搜索合家欢内容，与家长观看记录及缓存空间互不干扰。")
                                        .font(.system(size: 11.5))
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                        .lineSpacing(2)
                                    // Direct 1-tap Kids Mode exit button in split sidebar (`[R13-A-P2-03]`)
                                    Button {
                                        coordinator.requestExitKidsModeWithParentalGate()
                                    } label: {
                                        Label("家长验证退出", systemImage: "lock.open")
                                            .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.2)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                            .frame(maxWidth: .infinity)
                                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                            .background(Color.white.opacity(0.12), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                                            .overlay(
                                                RoundedRectangle(cornerRadius: 8, style: .continuous)
                                                    .strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7)
                                            )
                                    }
                                    .obsidianGlassButton(cornerRadius: 8)
                                }
                                .padding(10)
                                .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                            }
                        }
                    }

                    Divider().overlay(ObsidianPalette.borderHairline)

                    VStack(spacing: 8) {
                        HStack(spacing: 8) {
                            Menu {
                                Button {
                                    if coordinator.isKidsModeActive {
                                        coordinator.requestExitKidsModeWithParentalGate()
                                    }
                                } label: {
                                    HStack {
                                        Text("个人空间")
                                        if !coordinator.isKidsModeActive {
                                            Image(systemName: "checkmark")
                                        }
                                    }
                                }
                                Button {
                                    if !coordinator.isKidsModeActive {
                                        Task { await coordinator.requestEnterKidsMode() }
                                    }
                                } label: {
                                    HStack {
                                        Text("儿童模式（合家欢保护）")
                                        if coordinator.isKidsModeActive {
                                            Image(systemName: "checkmark")
                                        }
                                    }
                                }
                            } label: {
                                HStack(spacing: 8) {
                                    Image(systemName: coordinator.isKidsModeActive ? "figure.and.child.holdinghands" : "person.crop.circle")
                                        .font(.system(size: 14, weight: .semibold))
                                        .foregroundStyle(coordinator.isKidsModeActive ? ObsidianPalette.watchedMint : ObsidianPalette.textSecondary)
                                    Text(coordinator.isKidsModeActive ? "儿童模式" : "个人空间")
                                        .font(.system(size: 13, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .lineLimit(1)
                                    Spacer(minLength: 4)
                                    Image(systemName: "chevron.up.chevron.down")
                                        .font(.system(size: 10, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                }
                                .padding(.horizontal, 10)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 10, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                            }
                            .buttonStyle(.plain)

                        if !coordinator.isKidsModeActive {
                            let settingsSelected = coordinator.selectedSection == .profileAndSettings && coordinator.activeDetailItem == nil
                            Button {
                                coordinator.activeDetailItemID = nil
                                coordinator.selectedSection = .profileAndSettings
                                if autoCollapseOnSelect { iPadSidebarVisible = false }
                            } label: {
                                Image(systemName: settingsSelected ? "gearshape.fill" : "gearshape")
                                    .font(.system(size: 14.5, weight: .semibold))
                                    .foregroundStyle(settingsSelected ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                    .background(
                                        settingsSelected ? Color.white.opacity(0.22) : ObsidianPalette.bgCard,
                                        in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                                    )
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 10, style: .continuous).strokeBorder(
                                            settingsSelected ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline,
                                            lineWidth: settingsSelected ? 1.0 : 0.7
                                        )
                                    )
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel("设置")
                            .accessibilityAddTraits(settingsSelected ? [.isButton, .isSelected] : [.isButton])
                        }
                    }

                    if !coordinator.isKidsModeActive {
                        Button {
                            if autoCollapseOnSelect { iPadSidebarVisible = false }
                            coordinator.isPresentingAddServer = true
                        } label: {
                            Label("连接媒体服务器", systemImage: "plus.circle.fill")
                                .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding(.horizontal, 10)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 16)
            .frame(width: 244)
            .background(
                ZStack {
                    Rectangle().fill(.ultraThinMaterial)
                    Rectangle().fill(ObsidianPalette.bgElevated.opacity(0.86))
                }
                .ignoresSafeArea()
            )
            .overlay(alignment: .trailing) {
                Rectangle().fill(ObsidianPalette.borderHairline).frame(width: 0.7)
            }
    }

    private func iPadContentDetailStage(viewportWidth: CGFloat, topSafeArea: CGFloat, sidebarDockedVisible: Bool) -> some View {
        // When the iPad sidebar is collapsed on root pages (including 11" Portrait cold launch < 960pt),
        // present a native iPadOS 18 Floating Liquid-Glass Top Tab Bar so all primary sections stay 1-tap visible
        // while below-bar titles & settings stay 0pt flush with zero collision (`[R11-A-P1-04]`)!
        let showsCollapsedFloatingTabBar = !sidebarDockedVisible && coordinator.activeDetailItem == nil
        let iPadHeaderTopClearance = max(topSafeArea, 18)
        let pageContentTopClearance = showsCollapsedFloatingTabBar ? (iPadHeaderTopClearance + 58) : iPadHeaderTopClearance
        let detailBackLeadingOffset: CGFloat = sidebarDockedVisible ? 0 : 56
        let floatingTabs: [(section: FramaNavigationSection, title: String)] = coordinator.isKidsModeActive
            ? [(.home, "首页"), (.movies, "电影"), (.series, "剧集"), (.favorites, "收藏")]
            : [(.home, "首页"), (.movies, "电影"), (.series, "剧集"), (.favorites, "收藏"), (.profileAndSettings, "设置")]
        return ZStack(alignment: .topLeading) {
                Group {
                    if let detail = coordinator.activeDetailItem {
                        CinemaMediaDetailView(
                            coordinator: coordinator,
                            item: detail,
                            isCompactMobile: false,
                            topSafeClearance: iPadHeaderTopClearance,
                            leadingTitleOffset: detailBackLeadingOffset
                        )
                        .transition(.opacity)
                    } else {
                        switch coordinator.selectedSection {
                        case .home:
                            CinemaHomeView(coordinator: coordinator, isCompactMobile: false, isIPadSplitLayout: true)
                        case .movies:
                            CinemaLibraryView(
                                coordinator: coordinator,
                                title: "电影",
                                kindFilter: .movie,
                                topSafeClearance: pageContentTopClearance,
                                leadingTitleOffset: 0,
                                trailingTitleOffset: 0,
                                showsInlineCategoryMenu: false
                            )
                        case .series:
                            CinemaLibraryView(
                                coordinator: coordinator,
                                title: "剧集",
                                kindFilter: .series,
                                topSafeClearance: pageContentTopClearance,
                                leadingTitleOffset: 0,
                                trailingTitleOffset: 0,
                                showsInlineCategoryMenu: false
                            )
                        case .favorites:
                            CinemaLibraryView(
                                coordinator: coordinator,
                                title: "收藏",
                                forceFavoritesOnly: true,
                                topSafeClearance: pageContentTopClearance,
                                leadingTitleOffset: 0,
                                trailingTitleOffset: 0,
                                showsInlineCategoryMenu: false
                            )
                        case .downloads:
                            CinemaDownloadsView(
                                coordinator: coordinator,
                                topSafeClearance: pageContentTopClearance,
                                leadingTitleOffset: 0
                            )
                        case .search:
                            CinemaSearchView(
                                coordinator: coordinator,
                                topSafeClearance: pageContentTopClearance,
                                leadingTitleOffset: 0
                            )
                        case .profileAndSettings:
                            MobileProfileAndSettingsView(
                                coordinator: coordinator,
                                isIPadLayout: true,
                                onRequestCameraQRScan: onRequestCameraQRScan,
                                topSafeClearance: pageContentTopClearance,
                                leadingTitleOffset: 0,
                                centerContentHorizontally: true
                            )
                        }
                    }
                }
                .animation(reduceMotion ? nil : .easeOut(duration: 0.18), value: coordinator.activeDetailItemID)
                .frame(maxWidth: .infinity, maxHeight: .infinity)

                // Native iPadOS 18 Floating Top Navigation Bar when sidebar is collapsed (`[R11-A-P1-04, R11-A-P2-05]`)
                if !iPadSidebarVisible {
                    LinearGradient(
                        colors: [ObsidianPalette.bgDeep.opacity(0.90), ObsidianPalette.bgDeep.opacity(0.45), Color.clear],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .frame(height: max(topSafeArea, 14) + 10)
                    .ignoresSafeArea(edges: .top)
                    .allowsHitTesting(false)

                    ZStack {
                        // Centered iPadOS 18 Concentric Liquid-Glass Tab Pill:
                        // 44pt outer capsule (4pt equal padding) + 36pt inner selection capsule (`22-4=18pt` concentric `[R13-B-P1-04]`)!
                        if showsCollapsedFloatingTabBar {
                            HStack(spacing: 3) {
                                ForEach(floatingTabs, id: \.section) { tab in
                                    let active = coordinator.selectedSection == tab.section
                                    Button {
                                        coordinator.activeDetailItemID = nil
                                        coordinator.selectedSection = tab.section
                                    } label: {
                                        Text(tab.title)
                                            .obsidianFont(size: 13, weight: active ? .bold : .medium, maxScale: 1.15)
                                            .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                            .lineLimit(1)
                                            .padding(.horizontal, 13)
                                            .frame(height: 36)
                                            .background(
                                                active ? Color.white.opacity(0.20) : Color.clear,
                                                in: Capsule()
                                            )
                                            .contentShape(Capsule())
                                    }
                                    .obsidianGlassButton()
                                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                                }
                            }
                            .padding(4)
                            .frame(height: 44)
                            .background(
                                Capsule()
                                    .fill(.ultraThinMaterial)
                                    .overlay(Capsule().fill(Color.black.opacity(0.44)))
                            )
                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                            .shadow(color: Color.black.opacity(0.32), radius: 14, x: 0, y: 4)
                        }

                        HStack(spacing: 10) {
                            Button {
                                if reduceMotion {
                                    iPadSidebarVisible = true
                                } else {
                                    withAnimation(.spring(response: 0.26, dampingFraction: 0.85)) {
                                        iPadSidebarVisible = true
                                    }
                                }
                            } label: {
                                Image(systemName: "sidebar.left")
                                    .font(.system(size: 15, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .frame(width: 40, height: 40)
                                    .background(
                                        RoundedRectangle(cornerRadius: 11, style: .continuous)
                                            .fill(.ultraThinMaterial)
                                            .overlay(
                                                RoundedRectangle(cornerRadius: 11, style: .continuous)
                                                    .fill(Color.black.opacity(0.36))
                                            )
                                    )
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 11, style: .continuous)
                                            .strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8)
                                    )
                                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                    .contentShape(Rectangle())
                            }
                            .obsidianGlassButton(cornerRadius: 11)
                            .accessibilityLabel("展开侧边栏")

                            // Width-Adaptive Server Quick Switcher in Collapsed / Portrait iPad Top Bar:
                            // collapses to compact 40pt pill below 900pt so 720-899pt iPad split/portrait NEVER collides with centered Tab Pill (`[R13-B-P1-05]`)!
                            if showsCollapsedFloatingTabBar && !coordinator.isKidsModeActive, let srv = coordinator.activeServer {
                                let compactServerIconOnly = viewportWidth < 900
                                Menu {
                                    ForEach(coordinator.servers) { s in
                                        Button {
                                            Task { await coordinator.switchServer(to: s.id) }
                                        } label: {
                                            HStack {
                                                Text(Self.serverMenuDisplayLabel(s))
                                                if s.id == srv.id { Image(systemName: "checkmark") }
                                            }
                                        }
                                    }
                                    Divider()
                                    Button("线路管理与延迟测速…") {
                                        coordinator.openRouteManagement()
                                    }
                                    Button("连接新的媒体服务器…") {
                                        coordinator.isPresentingAddServer = true
                                    }
                                } label: {
                                    HStack(spacing: compactServerIconOnly ? 4 : 5) {
                                        Circle()
                                            .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                            .frame(width: 7, height: 7)
                                        if !compactServerIconOnly {
                                            Text(srv.name)
                                                .obsidianFont(size: 12, weight: .semibold, maxScale: 1.1)
                                                .foregroundStyle(ObsidianPalette.textPrimary)
                                                .lineLimit(1)
                                        }
                                        Image(systemName: "chevron.down")
                                            .font(.system(size: 9, weight: .bold))
                                            .foregroundStyle(ObsidianPalette.textSecondary)
                                    }
                                    .padding(.horizontal, compactServerIconOnly ? 10 : 12)
                                    .frame(maxWidth: compactServerIconOnly ? 44 : 148)
                                    .frame(height: 36)
                                    .background(
                                        Capsule()
                                            .fill(.ultraThinMaterial)
                                            .overlay(Capsule().fill(Color.black.opacity(0.42)))
                                    )
                                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.75))
                                    .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                                }
                                .obsidianGlassButton()
                                .accessibilityLabel("当前媒体服务器 \(srv.name)，轻点切换")
                            }

                            Spacer()

                            if coordinator.activeDetailItem == nil {
                                let cachedCount = coordinator.visibleDownloads.count
                                let downloadsActive = coordinator.selectedSection == .downloads
                                if cachedCount > 0 || !coordinator.offlineManager.isNetworkReachable || downloadsActive {
                                    Button {
                                        coordinator.openDownloadsSection()
                                    } label: {
                                        Image(systemName: !coordinator.offlineManager.isNetworkReachable ? "wifi.slash" : "arrow.down.circle")
                                            .font(.system(size: 14, weight: .semibold))
                                            .foregroundStyle(
                                                downloadsActive
                                                    ? ObsidianPalette.textPrimary
                                                    : (!coordinator.offlineManager.isNetworkReachable ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                                            )
                                            .frame(width: 36, height: 36)
                                            .background(
                                                Circle()
                                                    .fill(.ultraThinMaterial)
                                                    .overlay(Circle().fill(downloadsActive ? Color.white.opacity(0.22) : Color.black.opacity(0.40)))
                                            )
                                            .overlay(Circle().strokeBorder(downloadsActive ? Color.white.opacity(0.36) : ObsidianPalette.borderGlassHighlight, lineWidth: downloadsActive ? 0.95 : 0.7))
                                            .higTouchTarget()
                                    }
                                    .obsidianGlassButton()
                                    .accessibilityLabel(cachedCount > 0 ? "离线缓存，共 \(cachedCount) 部" : "离线缓存库")
                                    .accessibilityAddTraits(downloadsActive ? [.isButton, .isSelected] : .isButton)
                                }

                                if coordinator.isKidsModeActive {
                                    Button {
                                        coordinator.requestExitKidsModeWithParentalGate()
                                    } label: {
                                        HStack(spacing: 5) {
                                            Image(systemName: "lock.shield")
                                                .font(.system(size: 12, weight: .bold))
                                                .foregroundStyle(ObsidianPalette.watchedMint)
                                            Text("退出儿童")
                                                .obsidianFont(size: 12, weight: .semibold, maxScale: 1.15)
                                                .foregroundStyle(ObsidianPalette.textPrimary)
                                                .lineLimit(1)
                                        }
                                        .padding(.horizontal, 11)
                                        .frame(minHeight: 36)
                                        .background(
                                            Capsule()
                                                .fill(.ultraThinMaterial)
                                                .overlay(Capsule().fill(Color.black.opacity(0.46)))
                                        )
                                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                                        .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                                    }
                                    .obsidianGlassButton()
                                }

                                // Keep visual Search reachable in BOTH Personal & Kids collapsed modes (`[R11-A-P2-05, R13-A-P2-03]`)!
                                let searchActive = coordinator.selectedSection == .search
                                Button {
                                    coordinator.requestFocusSearchField()
                                } label: {
                                    Image(systemName: "magnifyingglass")
                                        .font(.system(size: 14, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .frame(width: 36, height: 36)
                                        .background(
                                            Circle()
                                                .fill(.ultraThinMaterial)
                                                .overlay(Circle().fill(searchActive ? Color.white.opacity(0.24) : Color.black.opacity(0.40)))
                                        )
                                        .overlay(Circle().strokeBorder(searchActive ? Color.white.opacity(0.38) : ObsidianPalette.borderGlassHighlight, lineWidth: searchActive ? 0.95 : 0.7))
                                        .higTouchTarget()
                                }
                                .obsidianGlassButton()
                                .accessibilityLabel("搜索影片")
                                .accessibilityAddTraits(searchActive ? [.isButton, .isSelected] : .isButton)
                            }
                        }
                    }
                    .padding(.horizontal, 28)
                    .padding(.top, iPadHeaderTopClearance)
                }
            }
    }
}

// MARK: - iOS / iPadOS Authentic Inset Grouped "Mine & Settings" View (52pt Rows, 30x30 Icon Wells, Zero Binary Hot-Update)

public struct MobileProfileAndSettingsView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    @ObservedObject private var offlineManager: OfflineDownloadManager
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var isPresentingOpenSourceNotices = false
    @State private var isPresentingReleaseChangelog = false
    @State private var pendingRemovalServer: CinemaServerDescriptor?
    @State private var settingsViewportWidth: CGFloat = 1024
    public let isIPadLayout: Bool
    public var onRequestCameraQRScan: (() -> Void)?
    public let topSafeClearance: CGFloat
    public let leadingTitleOffset: CGFloat
    public let centerContentHorizontally: Bool

    public init(
        coordinator: FramaAppCoordinator,
        isIPadLayout: Bool = false,
        onRequestCameraQRScan: (() -> Void)? = nil,
        topSafeClearance: CGFloat = 0,
        leadingTitleOffset: CGFloat = 0,
        centerContentHorizontally: Bool = false
    ) {
        self.coordinator = coordinator
        self.offlineManager = coordinator.offlineManager
        self.isIPadLayout = isIPadLayout
        self.onRequestCameraQRScan = onRequestCameraQRScan
        self.topSafeClearance = topSafeClearance
        self.leadingTitleOffset = leadingTitleOffset
        self.centerContentHorizontally = centerContentHorizontally
    }

    private var appDisplayVersion: String {
        let ver = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "0.2.0"
        return "v\(ver)"
    }

    private var appDistributionChannelLabel: String {
        if let receiptURL = Bundle.main.appStoreReceiptURL {
            if receiptURL.lastPathComponent == "sandboxReceipt" {
                return "TestFlight 预览版"
            }
            if FileManager.default.fileExists(atPath: receiptURL.path) {
                return "App Store 正式版"
            }
        }
        return "本地原生构建"
    }

    public var body: some View {
        let horizontalPad: CGFloat = isIPadLayout ? 28 : 16
        return ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: 20) {
                // Consistent across iPhone, iPad & macOS: "设置" title aligned 0pt with inset grouped cards (`[UX-05, R11-A-P1-04, R11-A-P3-01]`)!
                Text("设置")
                    .obsidianFont(size: isIPadLayout ? 26 : 30, weight: .bold, relativeTo: .largeTitle, maxScale: 1.25)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .frame(maxWidth: .infinity, minHeight: ObsidianMetrics.minTouchTarget, alignment: .leading)
                    .padding(.leading, leadingTitleOffset)

                VStack(alignment: .leading, spacing: 20) {
                // Group 0A: Local Offline Downloads (Shown on iPhone AND on iPad when sidebar is collapsed `[A-P2-06]`)
                if !isIPadLayout || topSafeClearance > 60 {
                    insetGroupedSection(header: "本机离线片库") {
                        insetActionRow(
                            icon: "arrow.down.circle",
                            color: ObsidianPalette.textPrimary,
                            title: "离线缓存影片",
                            subtitle: "管理本机已缓存影片与空间占用",
                            value: "\(coordinator.visibleDownloads.count) 部",
                            emphasizeValue: false
                        ) {
                            coordinator.openDownloadsSection()
                        }
                    }
                }

                // Group 0B: Connected Media Servers + 1-Screen Direct Add & Route Speed Probe (`[A9-P1-07]`)!
                if !coordinator.isKidsModeActive {
                    insetGroupedSection(header: "已连接的媒体服务器") {
                        ForEach(Array(coordinator.servers.enumerated()), id: \.element.id) { idx, srv in
                            let isCurrent = coordinator.activeServer?.id == srv.id
                            if idx > 0 {
                                insetDivider
                            }
                            HStack(spacing: 6) {
                                Button {
                                    if isCurrent {
                                        coordinator.openRouteManagement(for: srv.id)
                                    } else {
                                        Task { await coordinator.switchServer(to: srv.id) }
                                    }
                                } label: {
                                    if dynamicTypeSize.isAccessibilitySize {
                                        VStack(alignment: .leading, spacing: 6) {
                                            let userSuffix: String = {
                                                let u = srv.username.trimmingCharacters(in: .whitespacesAndNewlines)
                                                return (!u.isEmpty && u.lowercased() != "plex_oauth") ? " · \(u)" : ""
                                            }()
                                            HStack(alignment: .top, spacing: 12) {
                                                iconWell("server.rack", color: ObsidianPalette.serverDotColor(for: srv.serverKind))
                                                VStack(alignment: .leading, spacing: 3) {
                                                    HStack(alignment: .firstTextBaseline, spacing: 6) {
                                                        Circle()
                                                            .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                                            .frame(width: 7.5, height: 7.5)
                                                            .alignmentGuide(.firstTextBaseline) { d in d[VerticalAlignment.center] + 2.5 }
                                                        Text(srv.name)
                                                            .obsidianFont(size: 15, weight: isCurrent ? .semibold : .regular, maxScale: 1.75)
                                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                                            .lineLimit(2)
                                                            .fixedSize(horizontal: false, vertical: true)
                                                    }
                                                    Text("\(ObsidianPalette.serverKindDisplayName(srv.serverKind))\(userSuffix) · \(srv.hostSummary)")
                                                        .obsidianFont(size: 12, maxScale: 1.65)
                                                        .foregroundStyle(ObsidianPalette.textMuted)
                                                        .lineLimit(2)
                                                }
                                            }
                                            HStack(spacing: 6) {
                                                if isCurrent {
                                                    HStack(spacing: 4) {
                                                        Image(systemName: "checkmark.circle.fill")
                                                            .font(.system(size: 12, weight: .semibold))
                                                        Text("当前使用")
                                                            .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.55)
                                                    }
                                                    .foregroundStyle(ObsidianPalette.watchedMint)
                                                } else {
                                                    Text("切换服务器")
                                                        .obsidianFont(size: 12, weight: .semibold, maxScale: 1.55)
                                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                                        .padding(.horizontal, 10)
                                                        .frame(minHeight: 28)
                                                        .background(Color.white.opacity(0.09), in: Capsule())
                                                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                                                }
                                            }
                                            .padding(.leading, 42)
                                        }
                                        .padding(.leading, 16)
                                        .padding(.trailing, 4)
                                        .padding(.vertical, 12)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                        .contentShape(Rectangle())
                                    } else {
                                        let userSuffix: String = {
                                            let u = srv.username.trimmingCharacters(in: .whitespacesAndNewlines)
                                            return (!u.isEmpty && u.lowercased() != "plex_oauth") ? " · \(u)" : ""
                                        }()
                                        HStack(spacing: 12) {
                                            iconWell("server.rack", color: ObsidianPalette.serverDotColor(for: srv.serverKind))
                                            VStack(alignment: .leading, spacing: 2) {
                                                HStack(alignment: .firstTextBaseline, spacing: 6) {
                                                    Circle()
                                                        .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                                        .frame(width: 7.5, height: 7.5)
                                                        .alignmentGuide(.firstTextBaseline) { d in d[VerticalAlignment.center] + 2.5 }
                                                    Text(srv.name)
                                                        .obsidianFont(size: 15, weight: isCurrent ? .semibold : .regular, maxScale: 1.75)
                                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                                        .lineLimit(1)
                                                }
                                                Text("\(ObsidianPalette.serverKindDisplayName(srv.serverKind))\(userSuffix) · \(srv.hostSummary)")
                                                    .obsidianFont(size: 11.5, maxScale: 1.65)
                                                    .foregroundStyle(ObsidianPalette.textMuted)
                                                    .lineLimit(1)
                                            }
                                            Spacer(minLength: 4)
                                            if isCurrent {
                                                HStack(spacing: 4) {
                                                    Image(systemName: "checkmark.circle.fill")
                                                        .font(.system(size: 12, weight: .semibold))
                                                    Text("当前")
                                                        .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.5)
                                                }
                                                .foregroundStyle(ObsidianPalette.watchedMint)
                                            } else {
                                                Text("切换")
                                                    .obsidianFont(size: 12, weight: .semibold, maxScale: 1.5)
                                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                                    .padding(.horizontal, 10)
                                                    .frame(height: 28)
                                                    .background(Color.white.opacity(0.09), in: Capsule())
                                                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                                            }
                                        }
                                        .padding(.leading, 16)
                                        .padding(.trailing, 4)
                                        .padding(.vertical, 11)
                                        .frame(minHeight: 52)
                                        .contentShape(Rectangle())
                                    }
                                }
                                .obsidianRowButton()
                                .accessibilityLabel("\(srv.name)，\(isCurrent ? "当前服务器，轻点管理线路" : "轻点切换至此服务器")")

                                // Native iOS Action Menu on `···` gives 2-tap access to Account Switch / Route Probe / TV Push / Remove (`[R13-A-P2-04]`)!
                                Menu {
                                    Button {
                                        coordinator.openReauthenticationSheet(for: srv.id)
                                    } label: {
                                        Label("更新 / 切换登录账号…", systemImage: "person.badge.key")
                                    }
                                    Button {
                                        coordinator.openRouteManagement(for: srv.id)
                                    } label: {
                                        Label("线路管理与延迟测速…", systemImage: "bolt.horizontal.circle")
                                    }
                                    Button {
                                        coordinator.openTvPushWizard(for: srv.id)
                                    } label: {
                                        Label("推送该服务器至客厅电视…", systemImage: "tv.and.mediabox")
                                    }
                                    Divider()
                                    Button(role: .destructive) {
                                        pendingRemovalServer = srv
                                    } label: {
                                        Label("移除该服务器", systemImage: "trash")
                                    }
                                } label: {
                                    Image(systemName: "ellipsis.circle")
                                        .font(.system(size: 16, weight: .medium))
                                        .foregroundStyle(ObsidianPalette.textSecondary)
                                        .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                        .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                .padding(.trailing, 6)
                                .accessibilityLabel("管理 \(srv.name) 的账号、线路与移除")
                            }
                            .contextMenu {
                                Button("线路管理与延迟测速…") {
                                    coordinator.openRouteManagement(for: srv.id)
                                }
                                Button("推送该服务器至客厅电视…") {
                                    coordinator.openTvPushWizard(for: srv.id)
                                }
                                Divider()
                                Button(role: .destructive) {
                                    pendingRemovalServer = srv
                                } label: {
                                    Text("移除该服务器")
                                }
                            }
                        }

                        if !coordinator.servers.isEmpty {
                            insetDivider
                        }
                        insetActionRow(
                            icon: "plus.circle",
                            color: Color(red: 0.32, green: 0.71, blue: 0.30),
                            title: "连接新的媒体服务器",
                            subtitle: "支持 Emby / Jellyfin / Plex / 飞牛影视"
                        ) {
                            coordinator.isPresentingAddServer = true
                        }
                        insetDivider
                        insetActionRow(
                            icon: "bolt.horizontal.circle",
                            color: ObsidianPalette.accentGold,
                            title: "线路管理与延迟测速",
                            value: coordinator.activeServer.flatMap { $0.latencyMs.map { "\($0) ms" } },
                            emphasizeValue: (coordinator.activeServer?.latencyMs ?? 999) <= 110
                        ) {
                            coordinator.openRouteManagement()
                        }
                    }
                }

                // Group 1: Viewing Space & Parental Protection (Adaptive Vertical Stack under Accessibility Dynamic Type, `[B11-P1-04]`)
                insetGroupedSection(header: "观看空间与儿童保护") {
                    let spaceToggleButton = Button {
                        if coordinator.isKidsModeActive {
                            coordinator.requestExitKidsModeWithParentalGate()
                        } else {
                            Task { await coordinator.requestEnterKidsMode() }
                        }
                    } label: {
                        Text(coordinator.isKidsModeActive ? "家长退出" : "开启儿童模式")
                            .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.22)
                            .foregroundStyle(coordinator.isKidsModeActive ? ObsidianPalette.ctaText : ObsidianPalette.textPrimary)
                            .padding(.horizontal, 13)
                            .frame(minHeight: 36)
                            .background(
                                coordinator.isKidsModeActive ? ObsidianPalette.ctaFill : Color.white.opacity(0.14),
                                in: Capsule()
                            )
                            .overlay(
                                Capsule().strokeBorder(
                                    coordinator.isKidsModeActive ? Color.clear : ObsidianPalette.borderGlassHighlight,
                                    lineWidth: 0.8
                                )
                            )
                            .higTouchTarget(minWidth: 96, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    .obsidianGlassButton()

                    if dynamicTypeSize.isAccessibilitySize {
                        VStack(alignment: .leading, spacing: 10) {
                            HStack(alignment: .top, spacing: 12) {
                                iconWell("figure.and.child.holdinghands", color: coordinator.isKidsModeActive ? ObsidianPalette.watchedMint : Color(red: 0.36, green: 0.56, blue: 0.98))
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(coordinator.isKidsModeActive ? "儿童模式（保护中）" : "个人空间")
                                        .obsidianFont(size: 15, weight: .semibold, maxScale: 1.75)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                    Text(coordinator.isKidsModeActive ? "仅展示合家欢片源，退出需验证家长" : "完整访问全部片库与离线缓存")
                                        .obsidianFont(size: 12, maxScale: 1.65)
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                }
                            }
                            spaceToggleButton
                                .padding(.leading, 42)
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 12)
                    } else {
                        HStack(spacing: 12) {
                            iconWell("figure.and.child.holdinghands", color: coordinator.isKidsModeActive ? ObsidianPalette.watchedMint : Color(red: 0.36, green: 0.56, blue: 0.98))
                            VStack(alignment: .leading, spacing: 2) {
                                Text(coordinator.isKidsModeActive ? "儿童模式（保护中）" : "个人空间")
                                    .obsidianFont(size: 15, weight: .semibold, maxScale: 1.75)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                Text(coordinator.isKidsModeActive ? "仅展示合家欢片源，退出需验证家长" : "完整访问全部片库与离线缓存")
                                    .obsidianFont(size: 12, maxScale: 1.65)
                                    .foregroundStyle(ObsidianPalette.textMuted)
                                    .lineLimit(2)
                            }
                            Spacer()
                            spaceToggleButton
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 11)
                        .frame(minHeight: 56)
                    }

                    if !coordinator.isKidsModeActive {
                        insetDivider
                        insetActionRow(
                            icon: "lock.shield",
                            color: ObsidianPalette.watchedMint,
                            title: coordinator.hasConfiguredParentalPin ? "修改家长保护密码" : "设置家长保护密码",
                            subtitle: "加密存于系统钥匙串，退出儿童模式时验证"
                        ) {
                            if coordinator.hasConfiguredParentalPin {
                                coordinator.isPresentingChangeParentalPinSheet = true
                            } else {
                                coordinator.presentParentalPinSetup(enterKidsModeAfterSetup: false)
                            }
                        }
                    }
                }

                // Group 2: Playback, Subtitle Preferences & 5G Cellular Protection (Locked in Kids Mode — `[A9-P2-06]`!)
                if coordinator.isKidsModeActive {
                    insetGroupedSection(header: "播放、字幕与网络流量保护") {
                        HStack(spacing: 12) {
                            iconWell("lock.shield", color: ObsidianPalette.watchedMint)
                            Text("播放偏好、字幕与网络策略已由家长锁定（\(offlineManager.cellularPolicy.shortLabel)）")
                                .obsidianFont(size: 13.5, maxScale: 1.65)
                                .foregroundStyle(ObsidianPalette.textSecondary)
                            Spacer()
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                        .frame(minHeight: 54)
                    }
                } else {
                insetGroupedSection(header: "播放、字幕与网络流量保护") {
                    HStack(spacing: 12) {
                        iconWell("forward.end", color: ObsidianPalette.accentWarm)
                        Toggle(
                            "自动跳过剧集片头",
                            isOn: Binding(
                                get: { coordinator.autoSkipIntroEnabled },
                                set: { coordinator.persistAutoSkipIntroPreference($0) }
                            )
                        )
                        .obsidianFont(size: 15, maxScale: 1.75)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .toggleStyle(ObsidianSwitchToggleStyle())
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, dynamicTypeSize.isAccessibilitySize ? 6 : 0)
                    .frame(minHeight: 52)

                    insetDivider

                    HStack(spacing: 12) {
                        iconWell("play.rectangle.on.rectangle", color: ObsidianPalette.accentWarm)
                        Toggle(
                            "剧集播完自动连播下一集",
                            isOn: Binding(
                                get: { coordinator.autoPlayNextEpisodeEnabled },
                                set: { coordinator.persistAutoPlayNextEpisodePreference($0) }
                            )
                        )
                        .obsidianFont(size: 15, maxScale: 1.75)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .toggleStyle(ObsidianSwitchToggleStyle())
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, dynamicTypeSize.isAccessibilitySize ? 6 : 0)
                    .frame(minHeight: 52)

                    insetDivider

                    Menu {
                        Button("国语 / 中文优先") { coordinator.preferredAudioLanguageCode = "chi" }
                        Button("粤语优先") { coordinator.preferredAudioLanguageCode = "yue" }
                        Button("英语原声优先") { coordinator.preferredAudioLanguageCode = "eng" }
                        Button("日语原声优先") { coordinator.preferredAudioLanguageCode = "jpn" }
                    } label: {
                        HStack(spacing: 12) {
                            iconWell("speaker.wave.2", color: ObsidianPalette.accentWarm)
                            Text("默认优先音轨")
                                .obsidianFont(size: 15, maxScale: 1.75)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Spacer()
                            let audioLangName: String = {
                                switch coordinator.preferredAudioLanguageCode {
                                case "yue": return "粤语优先"
                                case "eng": return "英语原声"
                                case "jpn": return "日语原声"
                                default: return "中文优先"
                                }
                            }()
                            Text(audioLangName)
                                .obsidianFont(size: 13.5, maxScale: 1.55)
                                .foregroundStyle(ObsidianPalette.textMuted)
                            Image(systemName: "chevron.up.chevron.down")
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textMuted)
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, dynamicTypeSize.isAccessibilitySize ? 6 : 0)
                        .frame(minHeight: 52)
                        .contentShape(Rectangle())
                    }
                    .obsidianRowButton()

                    insetDivider

                    Menu {
                        Button("简体中文 / 双语") { coordinator.preferredSubtitleLanguageCode = "chi" }
                        Button("繁体中文") { coordinator.preferredSubtitleLanguageCode = "zht" }
                        Button("English") { coordinator.preferredSubtitleLanguageCode = "eng" }
                        Button("默认关闭字幕") { coordinator.preferredSubtitleLanguageCode = "off" }
                    } label: {
                        HStack(spacing: 12) {
                            iconWell("captions.bubble", color: ObsidianPalette.accentWarm)
                            Text("默认优先字幕")
                                .obsidianFont(size: 15, maxScale: 1.75)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Spacer()
                            let subLangName: String = {
                                switch coordinator.preferredSubtitleLanguageCode {
                                case "zht": return "繁体中文"
                                case "eng": return "English"
                                case "off": return "默认关闭"
                                default: return "简体中文"
                                }
                            }()
                            Text(subLangName)
                                .obsidianFont(size: 13.5, maxScale: 1.55)
                                .foregroundStyle(ObsidianPalette.textMuted)
                            Image(systemName: "chevron.up.chevron.down")
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textMuted)
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, dynamicTypeSize.isAccessibilitySize ? 6 : 0)
                        .frame(minHeight: 52)
                        .contentShape(Rectangle())
                    }
                    .obsidianRowButton()

                    insetDivider

                    HStack(spacing: 12) {
                        iconWell("rectangle.inset.bottomleading.filled", color: ObsidianPalette.accentWarm)
                        Toggle("字幕暗透底框（强高光增强）", isOn: $coordinator.isSubtitleBackdropBoxEnabled)
                            .obsidianFont(size: 15, maxScale: 1.75)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .toggleStyle(ObsidianSwitchToggleStyle())
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, dynamicTypeSize.isAccessibilitySize ? 6 : 0)
                    .frame(minHeight: 52)

                    insetDivider

                    if dynamicTypeSize.isAccessibilitySize {
                        VStack(alignment: .leading, spacing: 8) {
                            HStack(spacing: 12) {
                                iconWell("captions.bubble.fill", color: ObsidianPalette.accentWarm)
                                Text("默认字幕字号")
                                    .obsidianFont(size: 15, maxScale: 1.75)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                Spacer()
                                Text("\(Int((coordinator.playerEngine.subtitleScale * 100).rounded()))%")
                                    .font(.system(size: 13, weight: .semibold, design: .monospaced))
                                    .foregroundStyle(ObsidianPalette.textMuted)
                            }
                            ObsidianSettingsSlider(
                                value: Binding(
                                    get: { coordinator.playerEngine.subtitleScale },
                                    set: { coordinator.updateSubtitleScalePreference($0) }
                                ),
                                in: 0.6...1.8,
                                step: 0.05,
                                accessibilityTitle: "默认字幕字号缩放"
                            )
                            .frame(maxWidth: .infinity)
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                    } else {
                        HStack(spacing: 12) {
                            iconWell("captions.bubble.fill", color: ObsidianPalette.accentWarm)
                            Text("默认字幕字号")
                                .obsidianFont(size: 15, maxScale: 1.25)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Spacer()
                            ObsidianSettingsSlider(
                                value: Binding(
                                    get: { coordinator.playerEngine.subtitleScale },
                                    set: { coordinator.updateSubtitleScalePreference($0) }
                                ),
                                in: 0.6...1.8,
                                step: 0.05,
                                accessibilityTitle: "默认字幕字号缩放"
                            )
                            .frame(width: 132, height: 44)
                            Text("\(Int((coordinator.playerEngine.subtitleScale * 100).rounded()))%")
                                .font(.system(size: 12.5, weight: .semibold, design: .monospaced))
                                .foregroundStyle(ObsidianPalette.textMuted)
                                .frame(width: 42, alignment: .trailing)
                        }
                        .padding(.horizontal, 16)
                        .frame(minHeight: 52)
                    }

                    insetDivider

                    HStack(spacing: 12) {
                        iconWell("wifi", color: ObsidianPalette.switchOn)
                        Toggle("仅在 Wi-Fi 下自动下载离线影片", isOn: $offlineManager.wifiOnlyDownloads)
                            .obsidianFont(size: 15, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .toggleStyle(ObsidianSwitchToggleStyle())
                    }
                    .padding(.horizontal, 16)
                    .frame(minHeight: 52)

                    insetDivider

                    Menu {
                        ForEach(CellularStreamingPolicy.allCases) { policy in
                            Button {
                                offlineManager.cellularPolicy = policy
                            } label: {
                                HStack {
                                    Text(policy.title)
                                    if offlineManager.cellularPolicy == policy {
                                        Image(systemName: "checkmark")
                                    }
                                }
                            }
                        }
                    } label: {
                        HStack(spacing: 12) {
                            iconWell("antenna.radiowaves.left.and.right", color: Color(red: 0.25, green: 0.68, blue: 0.95))
                            Text("蜂窝网络播放画质")
                                .obsidianFont(size: 15, maxScale: 1.25)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Spacer()
                            Text(offlineManager.cellularPolicy.shortLabel)
                                .obsidianFont(size: 13.5, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.textMuted)
                            Image(systemName: "chevron.up.chevron.down")
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textMuted)
                        }
                        .padding(.horizontal, 16)
                        .frame(minHeight: 52)
                        .contentShape(Rectangle())
                    }
                    .obsidianRowButton()

                    insetDivider

                    insetActionRow(
                        icon: "trash",
                        color: ObsidianPalette.dangerRose,
                        title: "清理图片与海报缓存"
                    ) {
                        Task {
                            await OriginSafeImageLoader.shared.purgeAllCaches()
                            coordinator.presentToast("已清理图片与海报缓存")
                        }
                    }
                }
                }

                // Group 3: De-TV-focused Backup & Multi-Device Sync (`[A7-P2-2]`)
                if !coordinator.isKidsModeActive {
                    insetGroupedSection(header: "配置备份与多端协同") {
                        insetActionRow(
                            icon: "lock.doc",
                            color: Color(red: 0.25, green: 0.78, blue: 0.62),
                            title: "导出 / 导入 .frama 配置备份"
                        ) {
                            coordinator.openBackupImportWizard()
                        }
                        insetDivider
                        insetActionRow(
                            icon: "tv.and.mediabox",
                            color: Color(red: 0.36, green: 0.64, blue: 1.0),
                            title: "推送媒体服务器至客厅电视"
                        ) {
                            coordinator.openTvPushWizard()
                        }
                        if let onRequestCameraQRScan {
                            insetDivider
                            insetActionRow(
                                icon: "qrcode.viewfinder",
                                color: Color(red: 0.64, green: 0.49, blue: 0.98),
                                title: "扫一扫客厅电视二维码配服"
                            ) {
                                onRequestCameraQRScan()
                            }
                        }
                    }
                }

                // Group 4: Consumer-Friendly About, Release Notes & In-App Open-Source Notices Sheet (`[A-10, A-P2-05]`)
                insetGroupedSection(header: "关于 Frama 帧影") {
                    insetActionRow(
                        icon: "sparkles",
                        color: ObsidianPalette.bgSurface,
                        title: "版本与更新日志",
                        subtitle: appDistributionChannelLabel,
                        value: appDisplayVersion,
                        emphasizeValue: false
                    ) {
                        isPresentingReleaseChangelog = true
                    }

                    insetDivider

                    insetActionRow(
                        icon: "doc.text.magnifyingglass",
                        color: ObsidianPalette.bgSurface,
                        title: "开源许可与第三方声明"
                    ) {
                        isPresentingOpenSourceNotices = true
                    }

                    insetDivider

                    Text("账号凭据加密存储于系统钥匙串，网络流量默认遵循系统全局设置，不收集任何观影隐私。")
                        .obsidianFont(size: 12.5, maxScale: 1.75)
                        .foregroundStyle(ObsidianPalette.textMuted)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 12)
                }

                Spacer(minLength: 128)
                }
            }
            // Restrained 680pt HIG reading column horizontally centered in the iPad content stage (`[R12-A-P2-02]`)!
            .frame(maxWidth: isIPadLayout ? 680 : .infinity, alignment: .leading)
            .frame(maxWidth: .infinity, alignment: (isIPadLayout && centerContentHorizontally) ? .center : .leading)
            .padding(.horizontal, horizontalPad)
            .padding(.top, max(10, topSafeClearance))
        }
        .scrollDismissesKeyboard(.interactively)
        .background(
            ObsidianPalette.bgDeep
                .overlay(
                    GeometryReader { geo in
                        Color.clear
                            .onAppear { settingsViewportWidth = geo.size.width }
                            .onChange(of: geo.size.width) { _, w in settingsViewportWidth = w }
                    }
                )
        )
        .alert(
            "确认移除「\(pendingRemovalServer?.name ?? "")」？",
            isPresented: Binding(
                get: { pendingRemovalServer != nil },
                set: { if !$0 { pendingRemovalServer = nil } }
            )
        ) {
            Button("移除", role: .destructive) {
                if let srv = pendingRemovalServer {
                    pendingRemovalServer = nil
                    Task { await coordinator.removeConnectedServer(serverID: srv.id) }
                }
            }
            Button("取消", role: .cancel) {
                pendingRemovalServer = nil
            }
        } message: {
            Text("移除后将清理本机保存的连接信息与会话令牌，不会删除远端服务器上的任何影视文件。")
        }
        .sheet(isPresented: $isPresentingOpenSourceNotices) {
            OpenSourceLicensesSheetView()
        }
        .sheet(isPresented: $isPresentingReleaseChangelog) {
            ReleaseChangelogSheetView(versionText: appDisplayVersion, channelLabel: appDistributionChannelLabel)
        }
    }

    private func insetGroupedSection<Content: View>(header: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(header)
                .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.22)
                .foregroundStyle(ObsidianPalette.textMuted)
                .padding(.horizontal, 8)
            VStack(alignment: .leading, spacing: 0) {
                content()
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
        }
    }

    private var insetDivider: some View {
        Rectangle()
            .fill(ObsidianPalette.borderHairline)
            .frame(height: 0.6)
            .padding(.leading, 58)
    }

    // Subtractive Obsidian neutral icon well locked to ios-app.html & DESIGN_SYSTEM.md (ZERO rainbow blocks!)
    private func iconWell(_ systemName: String, color: Color) -> some View {
        let isDestructiveAccent = (color == ObsidianPalette.dangerRose)
        return ZStack {
            RoundedRectangle(cornerRadius: 7.5, style: .continuous)
                .fill(ObsidianPalette.bgCard)
                .frame(width: 30, height: 30)
                .overlay(
                    RoundedRectangle(cornerRadius: 7.5, style: .continuous)
                        .strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7)
                )
            Image(systemName: systemName)
                .font(.system(size: 13.5, weight: .semibold))
                .foregroundStyle(isDestructiveAccent ? color : ObsidianPalette.textPrimary.opacity(0.92))
        }
    }

    private func insetActionRow(
        icon: String,
        color: Color,
        leadingStatusDotColor: Color? = nil,
        title: String,
        subtitle: String? = nil,
        value: String? = nil,
        emphasizeValue: Bool = false,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            if dynamicTypeSize.isAccessibilitySize {
                VStack(alignment: .leading, spacing: 6) {
                    HStack(alignment: .center, spacing: 12) {
                        iconWell(icon, color: color)
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(alignment: .firstTextBaseline, spacing: 7) {
                                if let dotColor = leadingStatusDotColor {
                                    Circle()
                                        .fill(dotColor)
                                        .frame(width: 8, height: 8)
                                        .alignmentGuide(.firstTextBaseline) { d in d[VerticalAlignment.center] + 3 }
                                }
                                Text(title)
                                    .obsidianFont(size: 15, weight: .medium, maxScale: 1.75)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                            if let subtitle {
                                Text(subtitle)
                                    .obsidianFont(size: 12, maxScale: 1.65)
                                    .foregroundStyle(ObsidianPalette.textMuted)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                            if let value {
                                Text(value)
                                    .obsidianFont(size: 13, weight: .semibold, maxScale: 1.55)
                                    .monospacedDigit()
                                    .foregroundStyle(emphasizeValue ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 9)
                                    .padding(.vertical, 3)
                                    .background(ObsidianPalette.bgCard, in: Capsule())
                                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.6))
                            }
                        }
                        Spacer(minLength: 4)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textMuted)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
                .frame(minHeight: 54)
                .contentShape(Rectangle())
            } else {
                HStack(spacing: 12) {
                    iconWell(icon, color: color)
                    VStack(alignment: .leading, spacing: 2) {
                        HStack(alignment: .firstTextBaseline, spacing: 6) {
                            if let dotColor = leadingStatusDotColor {
                                Circle()
                                    .fill(dotColor)
                                    .frame(width: 7.5, height: 7.5)
                                    .alignmentGuide(.firstTextBaseline) { d in d[VerticalAlignment.center] + 2.5 }
                            }
                            Text(title)
                                .obsidianFont(size: 15, weight: .regular, maxScale: 1.75)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                        }
                        if let subtitle {
                            Text(subtitle)
                                .obsidianFont(size: 11.5, maxScale: 1.65)
                                .foregroundStyle(ObsidianPalette.textMuted)
                        }
                    }
                    Spacer()
                    if let value {
                        Text(value)
                            .obsidianFont(size: 13.5, maxScale: 1.55)
                            .monospacedDigit()
                            .foregroundStyle(emphasizeValue ? ObsidianPalette.watchedMint : ObsidianPalette.textSecondary)
                    }
                    Image(systemName: "chevron.right")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textMuted)
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 11)
                .frame(minHeight: 52)
                .contentShape(Rectangle())
            }
        }
        .obsidianRowButton()
    }
}

/// Clean in-app open-source license & third-party notices viewer (`[A-10]` — zero raw bundle paths in Settings!).
private struct OpenSourceLicensesSheetView: View {
    @Environment(\.dismiss) private var dismiss

    private var noticesContent: String {
        if let url = Bundle.main.url(forResource: "THIRD_PARTY_NOTICES", withExtension: "md"),
           let text = try? String(contentsOf: url, encoding: .utf8),
           !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        {
            return text
        }
        return """
        Frama 帧影 · 开源许可与第三方归属说明

        1. Frama 帧影主程序
        遵循 Mozilla Public License 2.0 (MPL-2.0) 开源协议。

        2. 音视频解封装与硬件解码组件
        • FFmpeg 7.1.1：以纯 LGPL-2.1 动态共享库方式集成，未启用任何 GPL、LGPL-3.0 或非自由编解码组件。
        • Apple VideoToolbox / AVFoundation / Metal：使用系统原生硬件解码、色彩管理与画中画能力。

        3. 网络与本地数据组件
        • FramaCoreKit (Rust)：统一负责 Emby / Jellyfin / Plex / 飞牛协议适配、多线路择优与 SQLite 本地离线状态存储；所有凭据加密保存于系统钥匙串。
        """
    }

    var body: some View {
        NavigationStack {
            ScrollView(.vertical, showsIndicators: true) {
                Text(noticesContent)
                    .obsidianFont(size: 13, maxScale: 1.25)
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .lineSpacing(4)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(20)
            }
            .background(ObsidianPalette.bgDeep)
            .navigationTitle("开源许可与第三方声明")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { dismiss() }
                }
            }
        }
        .preferredColorScheme(.dark)
    }
}

private struct ReleaseChangelogSheetView: View {
    let versionText: String
    let channelLabel: String
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    private var externalUpdateDestination: (label: String, icon: String, url: URL) {
        if channelLabel.contains("TestFlight") {
            return ("在 TestFlight 中查看更新", "airplane.circle", URL(string: "itms-beta://")!)
        }
        if channelLabel.contains("App Store"),
           let appStoreID = Bundle.main.infoDictionary?["FramaAppStoreID"] as? String,
           !appStoreID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
           let storeURL = URL(string: "itms-apps://itunes.apple.com/app/id\(appStoreID)")
        {
            return ("前往 App Store 检查更新", "arrow.up.forward.app", storeURL)
        }
        return ("查看开源版本发布页", "safari", URL(string: "https://github.com/luissuarez/frama/releases")!)
    }

    var body: some View {
        NavigationStack {
            ScrollView(.vertical, showsIndicators: true) {
                VStack(alignment: .leading, spacing: 16) {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Frama 帧影 \(versionText)")
                            .obsidianFont(size: 20, weight: .bold, relativeTo: .title2, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Text("\(channelLabel) · 遵循平台审核规范，仅通过官方商店或发行页更新")
                            .obsidianFont(size: 12.5, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textMuted)
                    }

                    VStack(alignment: .leading, spacing: 10) {
                        changelogPoint("四服统一原生底座：完整接入 Emby / Jellyfin / Plex / 飞牛影视，支持局域网 Bonjour 自动发现、剪贴板识别与多线路择优容灾。")
                        changelogPoint("旗舰硬解与色彩映射：原生 VideoToolbox / Metal 4K HDR10・HLG・杜比视界直出，支持内封/外挂 ASS・SRT 双语字幕解析与蓝光 PGS 位图字幕精准擦除。")
                        changelogPoint("流畅影院交互体验：iPhone 竖屏 16:9 伴随选集、横屏无边影院、iPad 分栏/浮层导航、画中画（PiP）与省电后台听剧无缝衔接。")
                        changelogPoint("儿童模式四重隔离：系统钥匙串家长密码保护、独立离线存储隔离与全链路凭据脱敏。")
                    }
                    .padding(16)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))

                    let dest = externalUpdateDestination
                    Button {
                        openURL(dest.url)
                    } label: {
                        HStack(spacing: 8) {
                            Image(systemName: dest.icon)
                                .font(.system(size: 14, weight: .semibold))
                            Text(dest.label)
                                .obsidianFont(size: 14, weight: .semibold, maxScale: 1.2)
                            Spacer()
                            Image(systemName: "arrow.up.right")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textMuted)
                        }
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 16)
                        .frame(minHeight: 48)
                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                        .contentShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                    }
                    .obsidianGlassButton()
                }
                .padding(20)
            }
            .background(ObsidianPalette.bgDeep)
            .navigationTitle("版本与更新日志")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { dismiss() }
                }
            }
        }
        .preferredColorScheme(.dark)
    }

    private func changelogPoint(_ text: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Circle()
                .fill(ObsidianPalette.accentGold)
                .frame(width: 5.5, height: 5.5)
                .padding(.top, 7)
            Text(text)
                .obsidianFont(size: 13.5, maxScale: 1.25)
                .foregroundStyle(ObsidianPalette.textSecondary)
                .lineSpacing(3)
        }
    }
}
