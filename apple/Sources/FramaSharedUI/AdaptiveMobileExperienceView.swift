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
    @State private var iPadSidebarVisible = true
    @State private var portraitCompanionTab: PortraitCompanionTab = .tracksAndSubtitles
    @State private var isImportingCompanionSubtitle = false

    public init(
        coordinator: FramaAppCoordinator,
        iPadSidebarInitiallyVisible: Bool = true,
        simulatedSafeAreaInsets: EdgeInsets? = nil,
        onRequestCameraQRScan: (() -> Void)? = nil,
        onRequestLandscapeToggle: (() -> Void)? = nil,
        airPlayButtonBuilder: (() -> AnyView)? = nil
    ) {
        self.coordinator = coordinator
        self._engine = ObservedObject(wrappedValue: coordinator.playerEngine)
        self._iPadSidebarVisible = State(initialValue: iPadSidebarInitiallyVisible)
        self.simulatedSafeAreaInsets = simulatedSafeAreaInsets
        self.onRequestCameraQRScan = onRequestCameraQRScan
        self.onRequestLandscapeToggle = onRequestLandscapeToggle
        self.airPlayButtonBuilder = airPlayButtonBuilder
    }

    public var body: some View {
        GeometryReader { geo in
            let w = geo.size.width
            let h = geo.size.height
            let isIPadWide = min(w, h) >= 660 && w >= 860
            let isPhoneLandscape = !isIPadWide && w > h
            let rawInsets = simulatedSafeAreaInsets ?? geo.safeAreaInsets
            let isOffscreenZeroSafeArea = (rawInsets.top == 0 && rawInsets.bottom == 0 && rawInsets.leading == 0 && rawInsets.trailing == 0)

            let resolvedTopSafeArea: CGFloat = isOffscreenZeroSafeArea
                ? (isIPadWide ? 24 : (isPhoneLandscape ? 0 : 59))
                : max(rawInsets.top, isIPadWide ? 20 : (isPhoneLandscape ? 0 : 20))
            let resolvedBottomSafeArea: CGFloat = isOffscreenZeroSafeArea
                ? (isIPadWide ? 18 : (isPhoneLandscape ? 20 : 26))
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

            ZStack(alignment: .top) {
                ObsidianPalette.bgDeep.ignoresSafeArea()

                if coordinator.isPresentingPlayer {
                    if isPhoneLandscape || isIPadWide {
                        // Fullscreen Edge-to-Edge Cinema (Real Dynamic Island & Home Indicator safe insets!)
                        CinemaPlayerContainerView(
                            coordinator: coordinator,
                            isMobileLandscapeStyle: true,
                            topBarLeadingInset: isPhoneLandscape ? symmetricStageHorizontal : 24,
                            topBarTrailingSafeInset: isPhoneLandscape ? rawInsets.trailing : 0,
                            leadingSafeInset: isPhoneLandscape ? resolvedLandscapeLead : 24,
                            stageHorizontalInset: symmetricStageHorizontal,
                            bottomSafeInset: resolvedBottomSafeArea,
                            onToggleFullscreen: isIPadWide ? nil : onRequestLandscapeToggle,
                            airPlayButtonBuilder: airPlayButtonBuilder
                        )
                    } else {
                        // iPhone Portrait Companion Mode: Respects real device status bar / Dynamic Island + 16:9 Stage!
                        phonePortraitCompanionPlayer(
                            width: w,
                            topSafeArea: resolvedTopSafeArea,
                            bottomSafeArea: resolvedBottomSafeArea
                        )
                    }
                } else if isIPadWide {
                    iPadSplitExperience(width: w, topSafeArea: resolvedTopSafeArea)
                } else {
                    phoneCompactTabExperience(
                        topSafeArea: resolvedTopSafeArea,
                        bottomSafeArea: resolvedBottomSafeArea
                    )
                }

                if let banner = coordinator.toastBanner {
                    if coordinator.isPresentingPlayer && (isPhoneLandscape || isIPadWide) {
                        HStack {
                            UndoToastOverlayView(
                                banner: banner,
                                onAction: { coordinator.triggerToastUndoAction() },
                                onDismiss: { coordinator.dismissToast() }
                            )
                            Spacer()
                        }
                        .padding(.leading, isPhoneLandscape ? 56 : 24)
                        .padding(.top, 58)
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
        }
        .preferredColorScheme(.dark)
        #if os(iOS)
        .statusBarHidden(coordinator.isPresentingPlayer)
        .persistentSystemOverlays(coordinator.isPresentingPlayer ? .hidden : .automatic)
        .background {
            // iPad Magic Keyboard & Hardware Keyboard Full Parity Shortcuts (`[A7-P1-06]`, `[C9-P1-02]`, `[A9-P2-04]`)
            let canFireSingleKeys = coordinator.isPresentingPlayer
                && !coordinator.hasAnyModalPresented
                && !TextInputFocusGuard.isEditingText(explicitFocusFlag: coordinator.isTextInputFocused)
            Group {
                Button("") {
                    guard !TextInputFocusGuard.isEditingText(explicitFocusFlag: coordinator.isTextInputFocused) else { return }
                    coordinator.isPresentingCommandPalette.toggle()
                }
                .keyboardShortcut("k", modifiers: [.command])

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
                    .disabled(!canFireSingleKeys)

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
                        coordinator.activeDetailItemID = nil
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
        .sheet(isPresented: $coordinator.isPresentingAddServer) {
            AddServerSheetView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingRouteProbe) {
            ServerRoutesSheetView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingTvPushWizard) {
            TvPushAndConfigSyncView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingCommandPalette) {
            SpotlightCommandPaletteView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingKidsExitPinPrompt) {
            KidsParentalPinSheetView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingInitialParentalPinSetup) {
            InitialParentalPinSetupSheetView(coordinator: coordinator)
        }
        .sheet(isPresented: $coordinator.isPresentingChangeParentalPinSheet) {
            ChangeParentalPinSheetView(coordinator: coordinator)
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

    // MARK: - iPhone Portrait Immersive Floating Glass Shell

    private func phoneCompactTabExperience(topSafeArea: CGFloat, bottomSafeArea: CGFloat) -> some View {
        ZStack(alignment: .bottom) {
            ZStack(alignment: .top) {
                Group {
                    if let detail = coordinator.activeDetailItem {
                        CinemaMediaDetailView(
                            coordinator: coordinator,
                            item: detail,
                            isCompactMobile: true,
                            topSafeClearance: topSafeArea
                        )
                    } else {
                        switch coordinator.selectedSection {
                        case .home:
                            CinemaHomeView(coordinator: coordinator, isCompactMobile: true)
                        case .movies, .series, .favorites:
                            CinemaLibraryView(
                                coordinator: coordinator,
                                title: coordinator.selectedSection == .favorites ? "我的收藏" : (coordinator.selectedSection == .series ? "剧集与纪实" : "电影"),
                                kindFilter: coordinator.selectedSection == .favorites ? nil : (coordinator.selectedSection == .series ? .series : .movie),
                                forceFavoritesOnly: coordinator.selectedSection == .favorites,
                                isCompactMobile: true,
                                topSafeClearance: topSafeArea + 8
                            )
                        case .downloads:
                            CinemaDownloadsView(coordinator: coordinator, isCompactMobile: true, topSafeClearance: topSafeArea + 8)
                        case .search:
                            CinemaSearchView(coordinator: coordinator, isCompactMobile: true, topSafeClearance: topSafeArea + 8)
                        case .profileAndSettings:
                            MobileProfileAndSettingsView(
                                coordinator: coordinator,
                                onRequestCameraQRScan: onRequestCameraQRScan,
                                topSafeClearance: topSafeArea + 8
                            )
                        }
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)

                // Top Status-Bar / Dynamic Island Soft Safety Mist (`[B9-P1-05]`):
                // prevents scrolled cards/titles from piercing raw status bar glyphs!
                if coordinator.activeDetailItem == nil {
                    LinearGradient(
                        colors: [
                            ObsidianPalette.bgDeep.opacity(coordinator.selectedSection == .home ? 0.58 : 0.90),
                            ObsidianPalette.bgDeep.opacity(coordinator.selectedSection == .home ? 0.18 : 0.48),
                            Color.clear,
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .frame(height: topSafeArea + 14)
                    .allowsHitTesting(false)
                }

                // Floating Translucent Top Server Pill ONLY on Home Hero (y >= 54pt clears Dynamic Island completely!)
                if coordinator.activeDetailItem == nil && coordinator.selectedSection == .home {
                    mobileFloatingTopServerBar
                        .padding(.top, topSafeArea)
                }
            }

            // Bottom Dark Mist Vignette + Solid Footer Base + Floating Liquid-Glass 4-Tab Bar (`[A9-P1-07]`, `[B9-P2-04]`)
            if coordinator.activeDetailItem == nil {
                ZStack(alignment: .bottom) {
                    LinearGradient(
                        stops: [
                            .init(color: Color.clear, location: 0.0),
                            .init(color: ObsidianPalette.bgDeep.opacity(0.86), location: 0.34),
                            .init(color: ObsidianPalette.bgDeep.opacity(0.98), location: 0.56),
                            .init(color: ObsidianPalette.bgDeep, location: 1.0),
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .frame(height: 112 + bottomSafeArea)
                    .allowsHitTesting(false)

                    HStack(spacing: 4) {
                        mobileTabButton(section: .home, title: "首页", icon: "house")
                        mobileTabButton(section: .movies, title: "媒体库", icon: "square.grid.2x2")
                        mobileTabButton(section: .search, title: "搜索", icon: "magnifyingglass")
                        mobileTabButton(section: .profileAndSettings, title: "我的", icon: "person.crop.circle")
                    }
                    .padding(.horizontal, 8)
                    .padding(.vertical, 6)
                    .frame(maxWidth: 420)
                    .background(
                        Capsule()
                            .fill(.ultraThinMaterial)
                            .overlay(Capsule().fill(ObsidianPalette.bgElevated.opacity(0.88)))
                    )
                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                    .shadow(color: Color.black.opacity(0.45), radius: 18, x: 0, y: 8)
                    .padding(.horizontal, 20)
                    .padding(.bottom, bottomSafeArea)
                }
                .ignoresSafeArea(edges: .bottom)
            }
        }
        .ignoresSafeArea(edges: .top)
    }

    private var mobileFloatingTopServerBar: some View {
        HStack(spacing: 10) {
            if coordinator.isKidsModeActive {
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
            } else {
                Menu {
                    ForEach(coordinator.servers) { srv in
                        Button {
                            Task { await coordinator.switchServer(to: srv.id) }
                        } label: {
                            HStack {
                                Text("\(srv.name) (\(ObsidianPalette.serverKindDisplayName(srv.serverKind)))")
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
                }
                .buttonStyle(.plain)
                .higTouchTarget(minWidth: 136, minHeight: ObsidianMetrics.minTouchTarget)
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
                }
                .buttonStyle(.plain)
                .higTouchTarget(minWidth: 72, minHeight: ObsidianMetrics.minTouchTarget)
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
            if section == .movies {
                coordinator.selectedSection = coordinator.lastLibrarySubSection
            } else {
                coordinator.selectedSection = section
            }
        } label: {
            VStack(spacing: 3) {
                Image(systemName: icon)
                    .font(.system(size: 16, weight: active ? .bold : .medium))
                Text(title)
                    .font(.system(size: 10.5, weight: active ? .bold : .medium))
            }
            .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textMuted)
            .frame(maxWidth: .infinity)
            .frame(minHeight: ObsidianMetrics.minTouchTarget)
            .background(
                active ? Color.white.opacity(0.14) : Color.clear,
                in: Capsule()
            )
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
    }

    // MARK: - iPhone Portrait 16:9 Companion Player (Dynamic Island Safe Zone + Rich Movie & Series Companion Tabs!)

    private func phonePortraitCompanionPlayer(width: CGFloat, topSafeArea: CGFloat, bottomSafeArea: CGFloat) -> some View {
        let videoHeight = max(216, round(width * 9.0 / 16.0))
        return VStack(spacing: 0) {
            // Respect full Dynamic Island / status bar area (never clamp to 54pt on larger Dynamic Island models!)
            Color.black
                .frame(height: topSafeArea)

            CinemaPlayerContainerView(
                coordinator: coordinator,
                isMobileLandscapeStyle: false,
                isEmbeddedInline16x9: true,
                topBarLeadingInset: 10,
                stageHorizontalInset: 10,
                bottomSafeInset: 6,
                onToggleFullscreen: onRequestLandscapeToggle,
                airPlayButtonBuilder: airPlayButtonBuilder
            )
            .frame(width: width, height: videoHeight)

            // Companion panel below 16:9 video: Segmented Tabs work richly for BOTH Movies and Series!
            ScrollView(.vertical, showsIndicators: false) {
                VStack(alignment: .leading, spacing: 16) {
                    if let item = coordinator.nowPlayingItem {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(item.title)
                                .font(.system(size: 18, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .lineLimit(2)
                            HStack(spacing: 8) {
                                if let ep = coordinator.nowPlayingEpisode {
                                    Text("\(ep.codeLabel) · \(ep.title)")
                                        .font(.system(size: 13, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textSecondary)
                                        .lineLimit(1)
                                } else {
                                    let companionRatingSuffix = item.communityRating > 0.05 ? " · ★ \(String(format: "%.1f", item.communityRating))" : ""
                                    Text("\(String(item.year)) · \(item.runtimeText)\(companionRatingSuffix)")
                                        .font(.system(size: 12.5, weight: .medium))
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                }
                            }
                        }

                        // Quick Companion Actions: Responsive on 375pt & Dynamic Type while equal-height on 402pt (`[B9-P1-01]`)!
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
                                    .accessibilityLabel("下一集")
                                }
                            }
                            .frame(minWidth: max(0, width - 32), alignment: .leading)
                        }

                        // Native Apple Continuous-Well Segmented Companion Control (`[B-P2-2]`)!
                        let availableTabs: [PortraitCompanionTab] = item.kind == .series
                            ? [.episodes, .tracksAndSubtitles, .playbackSettings, .synopsis]
                            : [.tracksAndSubtitles, .playbackSettings, .synopsis]
                        let activeTab = availableTabs.contains(portraitCompanionTab) ? portraitCompanionTab : availableTabs[0]

                        HStack(spacing: 3) {
                            ForEach(availableTabs) { tab in
                                let selected = activeTab == tab
                                Button {
                                    portraitCompanionTab = tab
                                } label: {
                                    Text(tab.rawValue)
                                        .obsidianFont(size: 12.5, weight: selected ? .bold : .medium, maxScale: 1.15)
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
                                }
                                .buttonStyle(.plain)
                                .higTouchTarget(minWidth: 68, minHeight: ObsidianMetrics.minTouchTarget)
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
            .onAppear {
                portraitCompanionTab = coordinator.nowPlayingItem?.kind == .series ? .episodes : .tracksAndSubtitles
            }
        }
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
                        }
                        .obsidianGlassButton()
                        .higTouchTarget(minWidth: 58, minHeight: ObsidianMetrics.minTouchTarget)
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                    }
                }
            }

            let eps = item.seasons[coordinator.selectedDetailSeason] ?? []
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
                                        .font(.system(size: 11.5, weight: .bold, design: .monospaced))
                                        .foregroundStyle(current ? ObsidianPalette.accentGold : ObsidianPalette.textSecondary)
                                    if ep.isPlayed {
                                        Image(systemName: "checkmark.circle.fill")
                                            .font(.system(size: 10.5))
                                            .foregroundStyle(ObsidianPalette.watchedMint)
                                    }
                                }
                                Text(ep.title)
                                    .font(.system(size: 13.5, weight: current ? .bold : .medium))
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
                    current ? ObsidianPalette.accentGold.opacity(0.14) : ObsidianPalette.bgElevated,
                    in: RoundedRectangle(cornerRadius: 11, style: .continuous)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 11, style: .continuous)
                        .strokeBorder(current ? ObsidianPalette.accentGold.opacity(0.5) : ObsidianPalette.borderHairline, lineWidth: 0.8)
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
                    Button {
                        isImportingCompanionSubtitle = true
                    } label: {
                        Label("导入字幕", systemImage: "doc.badge.plus")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                    }
                    .buttonStyle(.plain)
                    .higTouchTarget(minWidth: 74, minHeight: ObsidianMetrics.minTouchTarget)

                    Button {
                        Task { await coordinator.searchOnlineSubtitles() }
                    } label: {
                        Text(coordinator.isSearchingRemoteSubtitles ? "检索中…" : "在线搜索")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.accentGold)
                    }
                    .buttonStyle(.plain)
                    .higTouchTarget(minWidth: 68, minHeight: ObsidianMetrics.minTouchTarget)
                }

                Toggle("字幕暗透底框（强亮画面增强）", isOn: $coordinator.isSubtitleBackdropBoxEnabled)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .toggleStyle(ObsidianSwitchToggleStyle())
                    .padding(.horizontal, 12)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                Toggle("小窗与竖屏仅显示主字幕", isOn: $coordinator.compactStageMainSubtitleOnly)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .toggleStyle(ObsidianSwitchToggleStyle())
                    .padding(.horizontal, 12)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                HStack(spacing: 8) {
                    Text("字号 \(Int((engine.subtitleScale * 100).rounded()))%")
                        .font(.system(size: 12.5, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(width: 78, alignment: .leading)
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
                .padding(.horizontal, 12)
                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                if engine.isSelectedSubtitleExternalOrOverlay {
                    HStack(spacing: 6) {
                        Text(String(format: "字幕时间轴 %+.1fs", engine.subtitleDelaySec))
                            .font(.system(size: 12.5, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        if abs(engine.subtitleDelaySec) >= 0.05 {
                            Button("归零") { engine.setSubtitleDelay(seconds: 0) }
                                .buttonStyle(.plain)
                                .font(.system(size: 11.5, weight: .bold))
                                .foregroundStyle(ObsidianPalette.accentGold)
                                .padding(.horizontal, 10)
                                .frame(minHeight: 34)
                                .background(ObsidianPalette.bgCard, in: Capsule())
                                .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        Button("-0.1s") { engine.setSubtitleDelay(seconds: engine.subtitleDelaySec - 0.1) }
                            .buttonStyle(.plain)
                            .font(.system(size: 12, weight: .bold, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 34)
                            .background(ObsidianPalette.bgCard, in: Capsule())
                            .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)

                        Button("+0.1s") { engine.setSubtitleDelay(seconds: engine.subtitleDelaySec + 0.1) }
                            .buttonStyle(.plain)
                            .font(.system(size: 12, weight: .bold, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 34)
                            .background(ObsidianPalette.bgCard, in: Capsule())
                            .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)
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

                Button {
                    engine.selectSubtitleTrack(0)
                } label: {
                    HStack {
                        Text("关闭字幕")
                            .font(.system(size: 13))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        if engine.selectedSubtitleTrackID == 0 {
                            Image(systemName: "checkmark")
                                .foregroundStyle(ObsidianPalette.watchedMint)
                        }
                    }
                    .padding(.horizontal, 12)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .buttonStyle(.plain)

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
                    .font(.system(size: 12.5, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)
                HStack(spacing: 6) {
                    ForEach([0.75, 1.0, 1.25, 1.5, 2.0], id: \.self) { spd in
                        let active = abs(engine.playbackSpeed - spd) < 0.01
                        Button {
                            engine.setSpeed(spd)
                        } label: {
                            Text(String(format: "%.2gx", spd))
                                .font(.system(size: 12, weight: active ? .bold : .medium, design: .monospaced))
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
                            .font(.system(size: 11.5, weight: .semibold, design: .monospaced))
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
                        Button("关闭跳过") {
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: 0, outroDurationSec: 0) }
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 11.5, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .higTouchTarget(minWidth: 58, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    HStack(spacing: 6) {
                        Text(currentIntroEnd > 0 ? "片头 \(currentIntroEnd)s" : "片头未设")
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        if currentIntroEnd >= 15 {
                            Button("-15s") {
                                let next = Double(max(0, currentIntroEnd - 15))
                                Task { await coordinator.updateCustomSkipDurations(introEndSec: next, outroDurationSec: explicitOutro.map(Double.init)) }
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 11.5, weight: .bold, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 10)
                            .frame(minHeight: 34)
                            .background(ObsidianPalette.bgElevated, in: Capsule())
                            .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        Button("设为当前") {
                            let mark = max(5, min(360, engine.currentTimeSec.rounded()))
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: mark, outroDurationSec: explicitOutro.map(Double.init)) }
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 11.5, weight: .bold))
                        .foregroundStyle(ObsidianPalette.accentGold)
                        .padding(.horizontal, 10)
                        .frame(minHeight: 34)
                        .background(ObsidianPalette.bgElevated, in: Capsule())
                        .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)

                        Button("+15s") {
                            let next = Double(min(360, max(15, currentIntroEnd + 15)))
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: next, outroDurationSec: explicitOutro.map(Double.init)) }
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 11.5, weight: .bold, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 10)
                        .frame(minHeight: 34)
                        .background(ObsidianPalette.bgElevated, in: Capsule())
                        .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    HStack(spacing: 6) {
                        Text(explicitOutro.map { $0 > 0 ? "片尾 \($0)s" : "片尾关闭" } ?? "片尾未设")
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        Button("设为当前") {
                            let remain = max(5, min(360, (effectiveDur - engine.currentTimeSec).rounded()))
                            let introVal = currentIntroEnd > 0 ? Double(currentIntroEnd) : nil
                            Task { await coordinator.updateCustomSkipDurations(introEndSec: introVal, outroDurationSec: remain) }
                        }
                        .obsidianGlassButton()
                        .font(.system(size: 11.5, weight: .bold))
                        .foregroundStyle(ObsidianPalette.accentGold)
                        .padding(.horizontal, 10)
                        .frame(minHeight: 34)
                        .background(ObsidianPalette.bgElevated, in: Capsule())
                        .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)

                        ForEach([60, 90, 120], id: \.self) { sec in
                            let selected = explicitOutro.map { abs($0 - sec) <= 5 } ?? false
                            Button("\(sec)s") {
                                let introVal = currentIntroEnd > 0 ? Double(currentIntroEnd) : nil
                                Task { await coordinator.updateCustomSkipDurations(introEndSec: introVal, outroDurationSec: Double(sec)) }
                            }
                            .obsidianGlassButton()
                            .font(.system(size: 11.5, weight: selected ? .bold : .medium, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 10)
                            .frame(minHeight: 34)
                            .background(selected ? Color.white.opacity(0.20) : ObsidianPalette.bgElevated, in: Capsule())
                            .higTouchTarget(minWidth: 46, minHeight: ObsidianMetrics.minTouchTarget)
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
                .font(.system(size: 12.5, weight: .bold))
                .foregroundStyle(ObsidianPalette.textMuted)
            Text(item.overview.isEmpty ? "暂无剧情简介" : item.overview)
                .font(.system(size: 13.5))
                .lineSpacing(4)
                .foregroundStyle(ObsidianPalette.textSecondary)
        }
    }

    // MARK: - iPad Pro 13" / Stage Manager Split Sidebar Shell (Status-Bar Safe Top + Space Switcher + Scrollable Middle!)

    private func iPadSplitExperience(width: CGFloat, topSafeArea: CGFloat) -> some View {
        HStack(spacing: 0) {
            if iPadSidebarVisible {
                VStack(alignment: .leading, spacing: 12) {
                    HStack(spacing: 10) {
                        FramaBrandMark(size: 28)
                        VStack(alignment: .leading, spacing: 1) {
                            Text("Frama 帧影")
                                .font(.system(size: 16.5, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Text(coordinator.isKidsModeActive ? "儿童模式保护中" : "私人影院")
                                .font(.system(size: 11))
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
                                } label: {
                                    HStack(spacing: 10) {
                                        Image(systemName: sec == .favorites && selected ? "heart.fill" : sec.systemImage)
                                            .font(.system(size: 14.5, weight: .semibold))
                                            .foregroundStyle(sec == .favorites && selected ? ObsidianPalette.favoriteRose : ObsidianPalette.textPrimary)
                                            .frame(width: 22)
                                        Text(sec.title)
                                            .font(.system(size: 14, weight: selected ? .bold : .medium))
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
                                        Task { await coordinator.switchServer(to: srv.id) }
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
                                            if let ms = srv.latencyMs {
                                                LatencySignalBarsView(latencyMs: ms)
                                            }
                                        }
                                        .padding(.horizontal, 10)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(active ? Color.white.opacity(0.09) : Color.clear, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                                    }
                                    .buttonStyle(.plain)
                                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                                }
                            } else {
                                Divider()
                                    .overlay(ObsidianPalette.borderHairline)
                                    .padding(.vertical, 6)

                                VStack(alignment: .leading, spacing: 5) {
                                    Label("家长保护已锁定媒体源", systemImage: "lock.shield")
                                        .font(.system(size: 12, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                    Text("当前仅展示合家欢片源，并隔离搜索记录与离线缓存。")
                                        .font(.system(size: 11.5))
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                        .lineSpacing(2)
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

                            let settingsSelected = coordinator.selectedSection == .profileAndSettings && coordinator.activeDetailItem == nil
                            Button {
                                coordinator.activeDetailItemID = nil
                                coordinator.selectedSection = .profileAndSettings
                            } label: {
                                Image(systemName: "gearshape")
                                    .font(.system(size: 14.5, weight: .semibold))
                                    .foregroundStyle(settingsSelected ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                    .background(
                                        settingsSelected ? Color.white.opacity(0.14) : ObsidianPalette.bgCard,
                                        in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                                    )
                                    .overlay(RoundedRectangle(cornerRadius: 10, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel("设置")
                        }

                        if !coordinator.isKidsModeActive {
                            Button {
                                coordinator.isPresentingAddServer = true
                            } label: {
                                Label("连接媒体服务器", systemImage: "plus.circle.fill")
                                    .font(.system(size: 13.5, weight: .semibold))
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

            // 44pt button at leading=28pt -> right edge at 72pt; page padding(28) + offset(56) = 84pt (12pt crisp gap, ZERO collision!)
            let collapsedTitleOffset: CGFloat = iPadSidebarVisible ? 0 : 56
            let collapsedTrailingSearchOffset: CGFloat = (iPadSidebarVisible || coordinator.isKidsModeActive) ? 0 : 48
            let iPadHeaderTopClearance = max(topSafeArea, 18)
            ZStack(alignment: .topLeading) {
                Group {
                    if let detail = coordinator.activeDetailItem {
                        CinemaMediaDetailView(
                            coordinator: coordinator,
                            item: detail,
                            isCompactMobile: false,
                            topSafeClearance: iPadHeaderTopClearance,
                            leadingTitleOffset: collapsedTitleOffset
                        )
                    } else {
                        switch coordinator.selectedSection {
                        case .home:
                            CinemaHomeView(coordinator: coordinator, isCompactMobile: false, isIPadSplitLayout: true)
                        case .movies:
                            CinemaLibraryView(
                                coordinator: coordinator,
                                title: "电影",
                                kindFilter: .movie,
                                topSafeClearance: iPadHeaderTopClearance,
                                leadingTitleOffset: collapsedTitleOffset,
                                trailingTitleOffset: collapsedTrailingSearchOffset
                            )
                        case .series:
                            CinemaLibraryView(
                                coordinator: coordinator,
                                title: "剧集与纪实",
                                kindFilter: .series,
                                topSafeClearance: iPadHeaderTopClearance,
                                leadingTitleOffset: collapsedTitleOffset,
                                trailingTitleOffset: collapsedTrailingSearchOffset
                            )
                        case .favorites:
                            CinemaLibraryView(
                                coordinator: coordinator,
                                title: "我的收藏",
                                forceFavoritesOnly: true,
                                topSafeClearance: iPadHeaderTopClearance,
                                leadingTitleOffset: collapsedTitleOffset,
                                trailingTitleOffset: collapsedTrailingSearchOffset
                            )
                        case .downloads:
                            CinemaDownloadsView(
                                coordinator: coordinator,
                                topSafeClearance: iPadHeaderTopClearance,
                                leadingTitleOffset: collapsedTitleOffset
                            )
                        case .search:
                            CinemaSearchView(
                                coordinator: coordinator,
                                topSafeClearance: iPadHeaderTopClearance,
                                leadingTitleOffset: collapsedTitleOffset
                            )
                        case .profileAndSettings:
                            MobileProfileAndSettingsView(
                                coordinator: coordinator,
                                isIPadLayout: true,
                                onRequestCameraQRScan: onRequestCameraQRScan,
                                topSafeClearance: iPadHeaderTopClearance,
                                leadingTitleOffset: collapsedTitleOffset
                            )
                        }
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)

                // Compact Floating Glass Sidebar Expand Bar + Quick Server/Search/Kids Capsules when collapsed
                if !iPadSidebarVisible {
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
                        }
                        .buttonStyle(.plain)
                        .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                        .contentShape(Rectangle())
                        .accessibilityLabel("展开侧边栏")

                        if coordinator.isKidsModeActive {
                            Spacer()
                            Button {
                                coordinator.requestExitKidsModeWithParentalGate()
                            } label: {
                                HStack(spacing: 6) {
                                    Image(systemName: "lock.shield")
                                        .font(.system(size: 12, weight: .bold))
                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                    Text("儿童模式保护中 · 家长退出")
                                        .font(.system(size: 12.5, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                }
                                .padding(.horizontal, 13)
                                .frame(minHeight: 38)
                                .background(
                                    Capsule()
                                        .fill(.ultraThinMaterial)
                                        .overlay(Capsule().fill(Color.black.opacity(0.46)))
                                )
                                .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                            }
                            .buttonStyle(.plain)
                            .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                        } else if coordinator.activeDetailItem == nil && [.home, .movies, .series, .favorites].contains(coordinator.selectedSection) {
                            if coordinator.selectedSection == .home, let srv = coordinator.activeServer, !coordinator.isKidsModeActive {
                                Menu {
                                    ForEach(coordinator.servers) { s in
                                        Button {
                                            Task { await coordinator.switchServer(to: s.id) }
                                        } label: {
                                            HStack {
                                                Text(s.name)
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
                                    HStack(spacing: 6) {
                                        Circle()
                                            .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                            .frame(width: 7.5, height: 7.5)
                                        Text(srv.name)
                                            .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.15)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                        Image(systemName: "chevron.down")
                                            .font(.system(size: 9.5, weight: .bold))
                                            .foregroundStyle(ObsidianPalette.textSecondary)
                                    }
                                    .padding(.horizontal, 12)
                                    .frame(minHeight: 34)
                                    .background(.ultraThinMaterial, in: Capsule())
                                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                                }
                                .buttonStyle(.plain)
                                .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                            }

                            Spacer()

                            // Keep quick search button reachable in collapsed iPad library views too (`[A9-P2-08]`)!
                            Button {
                                coordinator.isPresentingCommandPalette = true
                            } label: {
                                Image(systemName: "magnifyingglass")
                                    .font(.system(size: 14, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .frame(width: 36, height: 36)
                                    .background(.ultraThinMaterial, in: Circle())
                                    .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                            }
                            .obsidianGlassButton()
                            .higTouchTarget()
                            .accessibilityLabel("快速搜索")
                        }
                    }
                    .padding(.horizontal, 28)
                    .padding(.top, iPadHeaderTopClearance)
                }
            }
        }
    }
}

// MARK: - iOS / iPadOS Authentic Inset Grouped "Mine & Settings" View (52pt Rows, 30x30 Icon Wells, Zero Binary Hot-Update)

public struct MobileProfileAndSettingsView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    @ObservedObject private var offlineManager: OfflineDownloadManager
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    public let isIPadLayout: Bool
    public var onRequestCameraQRScan: (() -> Void)?
    public let topSafeClearance: CGFloat
    public let leadingTitleOffset: CGFloat

    public init(
        coordinator: FramaAppCoordinator,
        isIPadLayout: Bool = false,
        onRequestCameraQRScan: (() -> Void)? = nil,
        topSafeClearance: CGFloat = 0,
        leadingTitleOffset: CGFloat = 0
    ) {
        self.coordinator = coordinator
        self.offlineManager = coordinator.offlineManager
        self.isIPadLayout = isIPadLayout
        self.onRequestCameraQRScan = onRequestCameraQRScan
        self.topSafeClearance = topSafeClearance
        self.leadingTitleOffset = leadingTitleOffset
    }

    private var appDisplayVersion: String {
        let ver = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "0.2.0"
        return "v\(ver)"
    }

    public var body: some View {
        GeometryReader { geo in
            let horizontalPad: CGFloat = isIPadLayout ? 28 : 16
            let availableWidth = max(0, geo.size.width - horizontalPad * 2)
            // When centered at `maxWidth: 760` on iPad, compute exact extra left margin so the 44pt collapsed
            // sidebar expand button NEVER collides AND the "设置" title aligns 0pt flush with cards (`[A9-P2-07]`)!
            let centeredExtraLeading = isIPadLayout ? max(0, (availableWidth - 760) * 0.5) : 0
            let effectiveTitleLeading = max(0, leadingTitleOffset - centeredExtraLeading)

            ScrollView(.vertical, showsIndicators: false) {
                VStack(alignment: .leading, spacing: 20) {
                    VStack(alignment: .leading, spacing: 20) {
                        Text(isIPadLayout ? "设置" : "我的")
                            .obsidianFont(size: isIPadLayout ? 26 : 30, weight: .bold, relativeTo: .largeTitle, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(maxWidth: .infinity, minHeight: ObsidianMetrics.minTouchTarget, alignment: .leading)
                            .padding(.leading, effectiveTitleLeading)

                // Group 0A: Local Offline Downloads (Omitted on iPad where primary sidebar already provides top-level "离线缓存", `[A11-P2-09]`)
                if !isIPadLayout {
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
                            if idx > 0 {
                                insetDivider
                            }
                            insetActionRow(
                                icon: "server.rack",
                                color: ObsidianPalette.serverDotColor(for: srv.serverKind),
                                leadingStatusDotColor: ObsidianPalette.serverDotColor(for: srv.serverKind),
                                title: srv.name,
                                subtitle: "\(ObsidianPalette.serverKindDisplayName(srv.serverKind)) · \(srv.hostSummary)",
                                value: coordinator.activeServer?.id == srv.id ? "当前使用" : nil,
                                emphasizeValue: coordinator.activeServer?.id == srv.id
                            ) {
                                if coordinator.activeServer?.id == srv.id {
                                    coordinator.openRouteManagement(for: srv.id)
                                } else {
                                    Task { await coordinator.switchServer(to: srv.id) }
                                }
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
                                    Task { await coordinator.removeConnectedServer(serverID: srv.id) }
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
                    }
                    .obsidianGlassButton()
                    .higTouchTarget(minWidth: 96, minHeight: ObsidianMetrics.minTouchTarget)

                    if dynamicTypeSize.isAccessibilitySize {
                        VStack(alignment: .leading, spacing: 10) {
                            HStack(alignment: .top, spacing: 12) {
                                iconWell("figure.and.child.holdinghands", color: coordinator.isKidsModeActive ? ObsidianPalette.watchedMint : Color(red: 0.36, green: 0.56, blue: 0.98))
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(coordinator.isKidsModeActive ? "儿童模式（保护中）" : "个人空间")
                                        .obsidianFont(size: 15, weight: .semibold, maxScale: 1.25)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                    Text(coordinator.isKidsModeActive ? "仅展示合家欢片源，退出需验证家长" : "完整访问全部片库与离线缓存")
                                        .obsidianFont(size: 12, maxScale: 1.25)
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
                                    .obsidianFont(size: 15, weight: .semibold, maxScale: 1.25)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                Text(coordinator.isKidsModeActive ? "仅展示合家欢片源，退出需验证家长" : "完整访问全部片库与离线缓存")
                                    .obsidianFont(size: 12, maxScale: 1.25)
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
                                .obsidianFont(size: 13.5, maxScale: 1.25)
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
                        .obsidianFont(size: 15, maxScale: 1.25)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .toggleStyle(ObsidianSwitchToggleStyle())
                    }
                    .padding(.horizontal, 16)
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
                        .obsidianFont(size: 15, maxScale: 1.25)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .toggleStyle(ObsidianSwitchToggleStyle())
                    }
                    .padding(.horizontal, 16)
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
                                .obsidianFont(size: 15, maxScale: 1.25)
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

                    Menu {
                        Button("简体中文 / 双语") { coordinator.preferredSubtitleLanguageCode = "chi" }
                        Button("繁体中文") { coordinator.preferredSubtitleLanguageCode = "zht" }
                        Button("English") { coordinator.preferredSubtitleLanguageCode = "eng" }
                        Button("默认关闭字幕") { coordinator.preferredSubtitleLanguageCode = "off" }
                    } label: {
                        HStack(spacing: 12) {
                            iconWell("captions.bubble", color: ObsidianPalette.accentWarm)
                            Text("默认优先字幕")
                                .obsidianFont(size: 15, maxScale: 1.25)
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

                    HStack(spacing: 12) {
                        iconWell("rectangle.inset.bottomleading.filled", color: ObsidianPalette.accentWarm)
                        Toggle("字幕轻透暗底框（强高光增强）", isOn: $coordinator.isSubtitleBackdropBoxEnabled)
                            .obsidianFont(size: 15, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .toggleStyle(ObsidianSwitchToggleStyle())
                    }
                    .padding(.horizontal, 16)
                    .frame(minHeight: 52)

                    insetDivider

                    if dynamicTypeSize.isAccessibilitySize {
                        VStack(alignment: .leading, spacing: 8) {
                            HStack(spacing: 12) {
                                iconWell("textformat.size", color: ObsidianPalette.accentWarm)
                                Text("默认字幕字号")
                                    .obsidianFont(size: 15, maxScale: 1.35)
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
                            iconWell("textformat.size", color: ObsidianPalette.accentWarm)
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

                // Group 3: Cross-Device Sync & TV Push (Server add/routes moved up to Group 0B for 1-screen access!)
                if !coordinator.isKidsModeActive {
                    insetGroupedSection(header: "跨设备协同与客厅电视推送") {
                        insetActionRow(
                            icon: "tv.and.mediabox",
                            color: Color(red: 0.36, green: 0.64, blue: 1.0),
                            title: "跨设备配置备份 & 推送客厅电视"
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

                // Group 4: Clean About & Open-Source Notice (Zero Jargon, Zero In-App Binary Update)
                insetGroupedSection(header: "关于 Frama 帧影") {
                    HStack(spacing: 12) {
                        iconWell("sparkles", color: ObsidianPalette.bgSurface)
                        Text("版本")
                            .obsidianFont(size: 15, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Spacer()
                        Text(appDisplayVersion)
                            .obsidianFont(size: 14, design: .monospaced, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textMuted)
                    }
                    .padding(.horizontal, 16)
                    .frame(minHeight: 50)

                    insetDivider

                    Text("账号凭据加密存储于系统钥匙串，网络遵循系统全局设置。应用遵循 MPL-2.0 开源许可；音视频解封装与解码组件基于纯 LGPL-2.1 FFmpeg 动态共享库（Frameworks/FramaFFmpegDynamic.framework，无 GPL / LGPL-3.0 污染），完整第三方归属见应用包内 THIRD_PARTY_NOTICES.md。")
                        .obsidianFont(size: 12.5, maxScale: 1.3)
                        .foregroundStyle(ObsidianPalette.textMuted)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 12)
                }

                    Spacer(minLength: 128)
                }
                .frame(maxWidth: isIPadLayout ? 760 : .infinity, alignment: .leading)
                .frame(maxWidth: .infinity, alignment: isIPadLayout ? .center : .leading)
                }
                .padding(.horizontal, horizontalPad)
                .padding(.top, max(10, topSafeClearance))
            }
            .background(ObsidianPalette.bgDeep)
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
                    HStack(alignment: .top, spacing: 12) {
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
                                    .obsidianFont(size: 15, weight: .medium, maxScale: 1.25)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                            if let subtitle {
                                Text(subtitle)
                                    .obsidianFont(size: 11.5, maxScale: 1.25)
                                    .foregroundStyle(ObsidianPalette.textMuted)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                            if let value {
                                Text(value)
                                    .obsidianFont(size: 13.5, weight: .semibold, design: .monospaced, maxScale: 1.2)
                                    .foregroundStyle(emphasizeValue ? ObsidianPalette.watchedMint : ObsidianPalette.textSecondary)
                            }
                        }
                        Spacer(minLength: 4)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textMuted)
                            .padding(.top, 8)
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
                                .obsidianFont(size: 15, weight: .regular, maxScale: 1.25)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                        }
                        if let subtitle {
                            Text(subtitle)
                                .obsidianFont(size: 11.5, maxScale: 1.25)
                                .foregroundStyle(ObsidianPalette.textMuted)
                        }
                    }
                    Spacer()
                    if let value {
                        Text(value)
                            .obsidianFont(size: 13.5, design: .monospaced, maxScale: 1.2)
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
