#if os(macOS)
import AppKit
import Foundation
import FramaCoreKit
import FramaPlayerKit
import SwiftUI
import UniformTypeIdentifiers

// MARK: - macOS Immersive Desktop Workbench (Translucent Floating Toolbar Over Full-Bleed Hero + Traffic-Light Safe Area)

public struct MacDesktopWorkbenchView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    public var onCheckForSparkleUpdates: (() -> Void)?

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.openSettings) private var openSettings
    @State private var isSpaceSwitcherOpen = false
    @State private var isDropTargeted = false
    @State private var isWindowFullScreen = false

    public init(
        coordinator: FramaAppCoordinator,
        onCheckForSparkleUpdates: (() -> Void)? = nil
    ) {
        self.coordinator = coordinator
        self.onCheckForSparkleUpdates = onCheckForSparkleUpdates
    }

    public var body: some View {
        ZStack(alignment: .top) {
            ObsidianPalette.bgDeep.ignoresSafeArea()

            if coordinator.isPresentingPlayer {
                CinemaPlayerContainerView(
                    coordinator: coordinator,
                    isMobileLandscapeStyle: false,
                    topBarLeadingInset: isWindowFullScreen ? 24 : 78,
                    stageHorizontalInset: 24,
                    bottomSafeInset: 18,
                    onToggleFullscreen: {
                        NSApp.keyWindow?.toggleFullScreen(nil)
                    }
                )
            } else {
                HStack(spacing: 0) {
                    if coordinator.isMacSidebarExpanded {
                        macSidebar
                    }
                    macMainContentStage
                }
            }

            // Drag & Drop Hover Indicator (Hidden in Kids Mode; accurately reflects Local Video + Subtitles + .frama Backup!)
            if isDropTargeted && !coordinator.isKidsModeActive && !coordinator.isSwitchingProfile {
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .strokeBorder(Color.white.opacity(0.65), style: StrokeStyle(lineWidth: 1.8, dash: [8, 6]))
                    .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .overlay(
                        Label(
                            coordinator.isPresentingPlayer
                                ? "松开以即时挂载 .ass / .srt 外挂字幕或切换播放本地影片"
                                : "松开以播放本地影片、挂载字幕或导入 .frama 加密备份包",
                            systemImage: "tray.and.arrow.down.fill"
                        )
                        .obsidianFont(size: 15, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 22)
                        .padding(.vertical, 12)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                    )
                    .padding(18)
                    .allowsHitTesting(false)
            }

            if let banner = coordinator.toastBanner {
                VStack {
                    Spacer()
                    UndoToastOverlayView(
                        banner: banner,
                        onAction: { coordinator.triggerToastUndoAction() },
                        onDismiss: { coordinator.dismissToast() }
                    )
                    .padding(.bottom, coordinator.isPresentingPlayer ? 136 : 26)
                }
                .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
            }

            // Native Window Chrome, Traffic-Light Generation Guard & Decoupled Float-on-Top / Mini-Window Bridge (`[LOCK-FLOAT-VS-MINI-DECOUPLED]`, `[C9-P1-05]`)
            MacWindowBridgeView(
                isFloatOnTop: coordinator.isFloatOnTopEnabled,
                isMiniPlayerMode: coordinator.isMiniPlayerModeEnabled,
                allowsMiniPlayerWindowSize: coordinator.isPresentingPlayer,
                hideTrafficLightsInCleanCinema: coordinator.isPresentingPlayer && coordinator.isPlayerPureCleanMode && !isWindowFullScreen,
                restoreStandardWindowTrigger: coordinator.macWindowRestoreStandardCounter,
                consumeSuppressMiniRestoreAnimation: {
                    let suppressed = coordinator.suppressNextMiniWindowRestoreAnimation
                    coordinator.suppressNextMiniWindowRestoreAnimation = false
                    return suppressed
                },
                onMainWindowClosing: {
                    if coordinator.isPresentingPlayer && !coordinator.pipController.isActive {
                        Task { await coordinator.stopAndClosePlayer() }
                    }
                }
            )
            .frame(width: 0, height: 0)
        }
        .preferredColorScheme(.dark)
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didEnterFullScreenNotification)) { _ in
            isWindowFullScreen = true
        }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didExitFullScreenNotification)) { _ in
            isWindowFullScreen = false
        }
        .onDrop(of: [.fileURL], isTargeted: $isDropTargeted) { providers in
            handleDroppedFiles(providers)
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
        .sheet(isPresented: $coordinator.isPresentingPreferences) {
            MacPreferencesSheetView(
                coordinator: coordinator,
                onCheckForSparkleUpdates: onCheckForSparkleUpdates
            )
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
        .alert("当前处于蜂窝热点 / 计费网络", isPresented: $coordinator.isPresentingCellularOriginalAlert) {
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
                    ? "当前片源为高码率原画视频，继续在线播放可能消耗较多流量。"
                    : "当前服务器未开启在线转码，无法压缩码率；继续播放将以原画直出，可能消耗较多热点流量。"
            )
        }
    }

    // MARK: - macOS Translucent Vibrancy Sidebar (52pt Brand Header Aligned 0pt With Right Floating Toolbar!)

    private var macSidebar: some View {
        VStack(alignment: .leading, spacing: 12) {
            // Single 52pt brand + sidebar-toggle header directly below system traffic-light safe area (zero dead void!)
            ZStack {
                MacWindowDragRegionView()
                    .frame(height: 52)

                HStack(spacing: 10) {
                    FramaBrandMark(size: 28)
                    VStack(alignment: .leading, spacing: 1) {
                        Text("Frama 帧影")
                            .font(.system(size: 15.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .lineLimit(1)
                        Text(coordinator.isKidsModeActive ? "儿童模式保护中" : "私人影院")
                            .font(.system(size: 11))
                            .foregroundStyle(coordinator.isKidsModeActive ? ObsidianPalette.watchedMint : ObsidianPalette.textMuted)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 4)
                    Button {
                        if reduceMotion {
                            coordinator.isMacSidebarExpanded = false
                        } else {
                            withAnimation(.spring(response: 0.25, dampingFraction: 0.86)) {
                                coordinator.isMacSidebarExpanded = false
                            }
                        }
                    } label: {
                        Image(systemName: "sidebar.left")
                            .font(.system(size: 13.5, weight: .medium))
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .frame(width: 32, height: 32)
                            .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                    }
                    .buttonStyle(.plain)
                    .higTouchTarget()
                    .help("收起侧边栏")
                    .accessibilityLabel("收起侧边栏")
                }
                .padding(.leading, 4)
            }
            .frame(height: 52)

            // Navigation Group (Refined Apple translucent glass active row — >= 44pt accessible hit target!)
            VStack(alignment: .leading, spacing: 3) {
                Text("片库")
                    .font(.system(size: 11, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textMuted)
                    .padding(.horizontal, 8)

                ForEach([
                    FramaNavigationSection.home,
                    .movies,
                    .series,
                    .favorites,
                    .downloads,
                    .search,
                ]) { sec in
                    let active = coordinator.selectedSection == sec && coordinator.activeDetailItem == nil
                    Button {
                        coordinator.activeDetailItemID = nil
                        coordinator.selectedSection = sec
                    } label: {
                        HStack(spacing: 10) {
                            Image(systemName: sec == .favorites && active ? "heart.fill" : sec.systemImage)
                                .font(.system(size: 13.5, weight: active ? .bold : .medium))
                                .foregroundStyle(
                                    sec == .favorites && active
                                        ? ObsidianPalette.favoriteRose
                                        : (active ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                )
                                .frame(width: 20)
                            Text(sec.title)
                                .font(.system(size: 13.5, weight: active ? .semibold : .regular))
                                .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                            Spacer()
                        }
                        .padding(.horizontal, 10)
                        .frame(minHeight: 40)
                        .background(
                            active ? Color.white.opacity(0.12) : Color.clear,
                            in: RoundedRectangle(cornerRadius: 9, style: .continuous)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 9, style: .continuous)
                                .strokeBorder(active ? Color.white.opacity(0.16) : Color.clear, lineWidth: 0.7)
                        )
                        .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    .obsidianRowButton()
                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                }
            }

            Divider().overlay(ObsidianPalette.borderHairline)

            // Connected Servers List (Locked & Protected when Kids Mode is active!)
            if !coordinator.isKidsModeActive {
                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        Text("媒体服务器")
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textMuted)
                        Spacer()
                        Button {
                            coordinator.isPresentingAddServer = true
                        } label: {
                            Image(systemName: "plus")
                                .font(.system(size: 12, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 28, height: 28)
                                .background(Color.white.opacity(0.08), in: Circle())
                        }
                        .buttonStyle(.plain)
                        .higTouchTarget()
                        .help("连接新的媒体服务器 (⌘N)")
                        .accessibilityLabel("连接媒体服务器")
                    }
                    .padding(.horizontal, 8)

                    ScrollView(.vertical, showsIndicators: false) {
                        VStack(spacing: 4) {
                            if coordinator.servers.isEmpty {
                                Button {
                                    coordinator.isPresentingAddServer = true
                                } label: {
                                    HStack(spacing: 8) {
                                        Image(systemName: "plus.circle")
                                            .font(.system(size: 13, weight: .semibold))
                                            .foregroundStyle(ObsidianPalette.textSecondary)
                                        Text("添加媒体服务器…")
                                            .font(.system(size: 12.5, weight: .medium))
                                            .foregroundStyle(ObsidianPalette.textSecondary)
                                        Spacer()
                                    }
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 8)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(Color.white.opacity(0.04), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                                }
                                .obsidianRowButton()
                            }
                            ForEach(coordinator.servers) { srv in
                                let isCurrent = coordinator.activeServer?.id == srv.id
                                Button {
                                    Task { await coordinator.switchServer(to: srv.id) }
                                } label: {
                                    HStack(spacing: 8) {
                                        Circle()
                                            .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                            .frame(width: 8, height: 8)
                                        VStack(alignment: .leading, spacing: 1) {
                                            Text(srv.name)
                                                .font(.system(size: 12.5, weight: isCurrent ? .semibold : .regular))
                                                .foregroundStyle(isCurrent ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                                .lineLimit(1)
                                            Text(ObsidianPalette.serverKindDisplayName(srv.serverKind))
                                                .font(.system(size: 10.5))
                                                .foregroundStyle(ObsidianPalette.textMuted)
                                        }
                                        Spacer()
                                        if let ms = srv.latencyMs {
                                            LatencySignalBarsView(latencyMs: ms)
                                        }
                                    }
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 8)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(
                                        isCurrent ? Color.white.opacity(0.10) : Color.clear,
                                        in: RoundedRectangle(cornerRadius: 9, style: .continuous)
                                    )
                                }
                                .obsidianRowButton()
                                .accessibilityAddTraits(isCurrent ? [.isButton, .isSelected] : [.isButton])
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
                        }
                    }
                }
            } else {
                VStack(alignment: .leading, spacing: 6) {
                    Label("家长保护已锁定媒体源", systemImage: "lock.shield")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.watchedMint)
                    Text("儿童模式下仅展示当前片库中的合家欢内容，已锁定服务器切换与配置修改。")
                        .font(.system(size: 11.5))
                        .foregroundStyle(ObsidianPalette.textMuted)
                        .lineSpacing(2)
                }
                .padding(10)
                .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            }

            Spacer(minLength: 8)

            Divider().overlay(ObsidianPalette.borderHairline)

            // Bottom Space Switcher (Custom SwiftUI Button + Popover so AppKit NSPopUpButton never strips bgCard or leaves gear floating!)
            HStack(spacing: 8) {
                Button {
                    isSpaceSwitcherOpen.toggle()
                } label: {
                    HStack(spacing: 6) {
                        Image(systemName: coordinator.isKidsModeActive ? "figure.and.child.holdinghands" : "person.crop.circle")
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundStyle(coordinator.isKidsModeActive ? ObsidianPalette.watchedMint : ObsidianPalette.textSecondary)
                        Text(coordinator.isKidsModeActive ? "儿童模式" : "个人空间")
                            .font(.system(size: 12.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .lineLimit(1)
                        Spacer(minLength: 4)
                        Image(systemName: "chevron.up.chevron.down")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textMuted)
                    }
                    .padding(.horizontal, 10)
                    .frame(height: 38)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 9, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                }
                .buttonStyle(.plain)
                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                .contentShape(Rectangle())
                .help("切换个人空间或儿童模式")
                .popover(isPresented: $isSpaceSwitcherOpen, arrowEdge: .top) {
                    VStack(alignment: .leading, spacing: 4) {
                        Button {
                            isSpaceSwitcherOpen = false
                            if coordinator.isKidsModeActive {
                                coordinator.requestExitKidsModeWithParentalGate()
                            }
                        } label: {
                            HStack(spacing: 8) {
                                Image(systemName: "person.crop.circle")
                                    .frame(width: 18)
                                Text("个人空间")
                                    .font(.system(size: 13, weight: !coordinator.isKidsModeActive ? .semibold : .regular))
                                Spacer()
                                if !coordinator.isKidsModeActive {
                                    Image(systemName: "checkmark")
                                        .font(.system(size: 11, weight: .bold))
                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                }
                            }
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 10)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(!coordinator.isKidsModeActive ? Color.white.opacity(0.10) : Color.clear, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                        }
                        .obsidianRowButton()
                        .accessibilityAddTraits(!coordinator.isKidsModeActive ? [.isButton, .isSelected] : [.isButton])

                        Button {
                            isSpaceSwitcherOpen = false
                            if !coordinator.isKidsModeActive {
                                Task { await coordinator.requestEnterKidsMode() }
                            }
                        } label: {
                            HStack(spacing: 8) {
                                Image(systemName: "figure.and.child.holdinghands")
                                    .frame(width: 18)
                                    .foregroundStyle(ObsidianPalette.watchedMint)
                                Text("儿童模式（合家欢保护）")
                                    .font(.system(size: 13, weight: coordinator.isKidsModeActive ? .semibold : .regular))
                                Spacer()
                                if coordinator.isKidsModeActive {
                                    Image(systemName: "checkmark")
                                        .font(.system(size: 11, weight: .bold))
                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                }
                            }
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 10)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(coordinator.isKidsModeActive ? Color.white.opacity(0.10) : Color.clear, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                        }
                        .obsidianRowButton()
                        .accessibilityAddTraits(coordinator.isKidsModeActive ? [.isButton, .isSelected] : [.isButton])
                    }
                    .padding(8)
                    .frame(width: 214)
                    .presentationBackground(.ultraThinMaterial)
                }

                Button {
                    if Bundle.main.bundleURL.pathExtension == "app" {
                        openSettings()
                    } else {
                        coordinator.openMacSettingsWindow()
                    }
                } label: {
                    Image(systemName: "gearshape")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .frame(width: 38, height: 38)
                        .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 9, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                }
                .buttonStyle(.plain)
                .higTouchTarget()
                .help("设置 (⌘,)")
                .accessibilityLabel("设置")
            }
        }
        .padding(.horizontal, 14)
        .padding(.top, 0)
        .padding(.bottom, 12)
        .frame(width: 242)
        .background(
            ZStack {
                MacNativeSidebarVibrancyView()
                Rectangle().fill(ObsidianPalette.bgElevated.opacity(0.64))
            }
            .ignoresSafeArea()
        )
        .overlay(alignment: .trailing) {
            Rectangle().fill(ObsidianPalette.borderHairline).frame(width: 0.7)
        }
    }

    // MARK: - Main Content Stage with Immersive Translucent Floating Top Bar (Zero Solid Black Header Strip!)

    private var macMainContentStage: some View {
        ZStack(alignment: .top) {
            Group {
                if let detail = coordinator.activeDetailItem {
                    CinemaMediaDetailView(
                        coordinator: coordinator,
                        item: detail,
                        isCompactMobile: false,
                        showsInlineTopBackBar: false
                    )
                } else {
                    switch coordinator.selectedSection {
                    case .home:
                        CinemaHomeView(coordinator: coordinator, isCompactMobile: false)
                    case .movies:
                        CinemaLibraryView(coordinator: coordinator, title: "电影", kindFilter: .movie, topSafeClearance: 48)
                    case .series:
                        CinemaLibraryView(coordinator: coordinator, title: "剧集与纪实", kindFilter: .series, topSafeClearance: 48)
                    case .favorites:
                        CinemaLibraryView(coordinator: coordinator, title: "我的收藏", forceFavoritesOnly: true, topSafeClearance: 48)
                    case .downloads:
                        CinemaDownloadsView(coordinator: coordinator, topSafeClearance: 48)
                    case .search:
                        CinemaSearchView(coordinator: coordinator, topSafeClearance: 48)
                    case .profileAndSettings:
                        CinemaHomeView(coordinator: coordinator, isCompactMobile: false)
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)

            // Floating Translucent Top Toolbar (with gentle top vignette so bright snowfield scrolling stays legible!)
            ZStack(alignment: .top) {
                LinearGradient(
                    colors: [Color.black.opacity(0.32), Color.clear],
                    startPoint: .top,
                    endPoint: .bottom
                )
                .frame(height: 68)
                .allowsHitTesting(false)

                ZStack {
                    MacWindowDragRegionView()
                        .frame(height: 52)

                    HStack(spacing: 10) {
                        if !coordinator.isMacSidebarExpanded {
                            Button {
                                if reduceMotion {
                                    coordinator.isMacSidebarExpanded = true
                                } else {
                                    withAnimation(.spring(response: 0.25, dampingFraction: 0.86)) {
                                        coordinator.isMacSidebarExpanded = true
                                    }
                                }
                            } label: {
                                Image(systemName: "sidebar.left")
                                    .font(.system(size: 13.5, weight: .medium))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .frame(width: 32, height: 32)
                                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                                    .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                            }
                            .buttonStyle(.plain)
                            .higTouchTarget()
                            .help("展开侧边栏")
                            .accessibilityLabel("展开侧边栏")
                        }

                        // Single-row Back Button when viewing Detail on macOS (eliminates double-stacked top bars!)
                        if coordinator.activeDetailItem != nil {
                            Button {
                                coordinator.activeDetailItemID = nil
                            } label: {
                                HStack(spacing: 5) {
                                    Image(systemName: "chevron.left")
                                        .font(.system(size: 12.5, weight: .bold))
                                    Text("返回片库")
                                        .font(.system(size: 12.5, weight: .semibold))
                                }
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 12)
                                .frame(minHeight: 32)
                                .background(
                                    Capsule()
                                        .fill(.ultraThinMaterial)
                                        .overlay(Capsule().fill(Color.black.opacity(0.38)))
                                )
                                .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                            }
                            .buttonStyle(.plain)
                            .higTouchTarget(minWidth: 86, minHeight: ObsidianMetrics.minTouchTarget)
                            .help("返回上一页 (Esc)")
                        }

                        // Active Server Dropdown Menu Pill: shown when sidebar is collapsed or Kids Mode protection badge is active
                        // so expanded desktop workbench avoids displaying duplicate server names (`[A11-P2-03]`)!
                        if let srv = coordinator.activeServer, (!coordinator.isMacSidebarExpanded || coordinator.isKidsModeActive) {
                            if coordinator.isKidsModeActive {
                                HStack(spacing: 7) {
                                    Image(systemName: "figure.and.child.holdinghands")
                                        .font(.system(size: 11.5, weight: .bold))
                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                    Text("\(srv.name) · 儿童保护")
                                        .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.15)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .lineLimit(1)
                                        .truncationMode(.tail)
                                        .frame(maxWidth: 220, alignment: .leading)
                                }
                                .padding(.horizontal, 12)
                                .frame(minHeight: 32)
                                .background(
                                    Capsule()
                                        .fill(.ultraThinMaterial)
                                        .overlay(Capsule().fill(Color.black.opacity(0.46)))
                                )
                                .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                            } else {
                                Menu {
                                    ForEach(coordinator.servers) { itemSrv in
                                        Button {
                                            Task { await coordinator.switchServer(to: itemSrv.id) }
                                        } label: {
                                            HStack {
                                                Text("\(itemSrv.name) (\(ObsidianPalette.serverKindDisplayName(itemSrv.serverKind)))")
                                                if itemSrv.id == srv.id {
                                                    Image(systemName: "checkmark")
                                                }
                                            }
                                        }
                                    }
                                    Divider()
                                    Button("线路管理与延迟测速…") {
                                        coordinator.openRouteManagement(for: srv.id)
                                    }
                                    Button("连接新的媒体服务器…") {
                                        coordinator.isPresentingAddServer = true
                                    }
                                } label: {
                                    HStack(spacing: 7) {
                                        Circle()
                                            .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                            .frame(width: 7.5, height: 7.5)
                                        Text(srv.name)
                                            .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.15)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                            .lineLimit(1)
                                            .truncationMode(.tail)
                                            .frame(maxWidth: 200, alignment: .leading)
                                        if let ms = srv.latencyMs {
                                            Text("\(ms) ms")
                                                .font(.system(size: 11.5, weight: .medium, design: .monospaced))
                                                .foregroundStyle(ObsidianPalette.watchedMint)
                                        }
                                        Image(systemName: "chevron.down")
                                            .font(.system(size: 9.5, weight: .bold))
                                            .foregroundStyle(ObsidianPalette.textSecondary)
                                    }
                                    .padding(.horizontal, 12)
                                    .frame(minHeight: 32)
                                    .background(
                                        Capsule()
                                            .fill(.ultraThinMaterial)
                                            .overlay(Capsule().fill(Color.black.opacity(0.46)))
                                    )
                                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                                }
                                .buttonStyle(.plain)
                                .higTouchTarget(minWidth: 120, minHeight: ObsidianMetrics.minTouchTarget)
                                .help("切换媒体服务器或管理线路延迟")
                            }
                        }

                        Spacer()

                        // Cmd+K Spotlight Command Trigger (High contrast over sunlit snow backdrops, `[B9-P2-05]`)
                        Button {
                            coordinator.isPresentingCommandPalette = true
                        } label: {
                            HStack(spacing: 8) {
                                Image(systemName: "magnifyingglass")
                                    .font(.system(size: 12.5, weight: .medium))
                                    .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.88))
                                Text("搜索片名、演员…")
                                    .obsidianFont(size: 12.5, maxScale: 1.15)
                                    .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.86))
                                    .lineLimit(1)
                                    .fixedSize(horizontal: true, vertical: false)
                                Text("⌘K")
                                    .font(.system(size: 11, weight: .semibold, design: .monospaced))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Color.white.opacity(0.14), in: RoundedRectangle(cornerRadius: 5))
                            }
                            .padding(.horizontal, 12)
                            .frame(minHeight: 32)
                            .background(
                                Capsule()
                                    .fill(.ultraThinMaterial)
                                    .overlay(Capsule().fill(Color.black.opacity(0.48)))
                            )
                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.75))
                        }
                        .obsidianGlassButton()
                        .higTouchTarget(minWidth: 180, minHeight: ObsidianMetrics.minTouchTarget)
                        .help("打开快速搜索与命令面板 (⌘K)")

                        // High-frequency Refresh Catalog Button
                        Button {
                            Task { await coordinator.reloadLiveServersAndHome() }
                        } label: {
                            Image(systemName: "arrow.clockwise")
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 32, height: 32)
                                .background(
                                    Circle()
                                        .fill(.ultraThinMaterial)
                                        .overlay(Circle().fill(Color.black.opacity(0.35)))
                                )
                                .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                        }
                        .buttonStyle(.plain)
                        .higTouchTarget()
                        .help("同步最新片库与播放进度")
                        .accessibilityLabel("刷新片库")
                    }
                    .padding(.horizontal, 24)
                }
                .frame(height: 52)
            }
        }
    }

    private func handleDroppedFiles(_ providers: [NSItemProvider]) -> Bool {
        // Outermost Kids Mode gate (`[D10-P1-02]`): NEVER read or stage dropped files while Kids Mode is active!
        if coordinator.isKidsModeActive || coordinator.isSwitchingProfile {
            coordinator.presentToast("儿童模式下已锁定外部文件拖入")
            return false
        }
        guard !providers.isEmpty else { return false }
        // Collect ALL dropped files (e.g. Finder multi-selection `Movie.mkv + Movie.ass`, `[A12-P1-07]`)
        // and process in deterministic order: 1) Video -> 2) External Subtitle -> 3) `.frama` Backup!
        let lock = NSLock()
        var collectedURLs: [URL] = []
        let group = DispatchGroup()
        for provider in providers where provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
            group.enter()
            provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { item, _ in
                defer { group.leave() }
                let resolvedURL: URL?
                if let data = item as? Data {
                    resolvedURL = URL(dataRepresentation: data, relativeTo: nil)
                } else if let url = item as? URL {
                    resolvedURL = url
                } else {
                    resolvedURL = nil
                }
                if let fileURL = resolvedURL {
                    lock.lock()
                    collectedURLs.append(fileURL)
                    lock.unlock()
                }
            }
        }
        group.notify(queue: .main) {
            Task { @MainActor in
                guard !coordinator.isKidsModeActive && !coordinator.isSwitchingProfile else {
                    coordinator.presentToast("儿童模式下已锁定外部文件拖入")
                    return
                }
                let ordered = collectedURLs.sorted { lhs, rhs in
                    func rank(_ u: URL) -> Int {
                        let ext = u.pathExtension.lowercased()
                        if FramaAppCoordinator.supportedLocalVideoExtensions.contains(ext) { return 0 }
                        if ["ass", "ssa", "srt", "vtt", "sub"].contains(ext) { return 1 }
                        return 2
                    }
                    return rank(lhs) < rank(rhs)
                }
                for fileURL in ordered {
                    let ext = fileURL.pathExtension.lowercased()
                    let lowerName = fileURL.lastPathComponent.lowercased()
                    if ["ass", "ssa", "srt", "vtt", "sub"].contains(ext) {
                        coordinator.mountScopedLocalSubtitle(fileURL: fileURL)
                    } else if FramaAppCoordinator.supportedLocalVideoExtensions.contains(ext) {
                        await coordinator.openLocalVideoFile(fileURL)
                    } else if ext == "frama" || lowerName.hasSuffix(".frama.txt") || ext == "txt" {
                        let scoped = fileURL.startAccessingSecurityScopedResource()
                        defer { if scoped { fileURL.stopAccessingSecurityScopedResource() } }
                        do {
                            let validated = try FramaBackupFileReader.readValidatedBackupText(from: fileURL)
                            if ext == "frama" || lowerName.hasSuffix(".frama.txt") || validated.hasPrefix("FRAMA") || validated.contains("ciphertext") {
                                coordinator.handleIncomingEncryptedBackupPayload(validated)
                            } else {
                                coordinator.presentToast("暂不支持拖入 .\(ext) 文件（支持本地影片、外挂字幕或 .frama 备份包）")
                            }
                        } catch {
                            if ext == "frama" || lowerName.hasSuffix(".frama.txt") {
                                coordinator.presentToast(error.localizedDescription)
                            } else {
                                coordinator.presentToast("暂不支持拖入 .\(ext) 文件（支持本地影片、外挂字幕或 .frama 备份包）")
                            }
                        }
                    } else {
                        coordinator.presentToast("暂不支持拖入 .\(ext) 文件（支持本地影片、外挂字幕或 .frama 备份包）")
                    }
                }
            }
        }
        return true
    }
}

// MARK: - macOS Native Preferences Window (Icon Sidebar + Clean Natural Copy + TV Sync Entry)

public struct MacPreferencesSheetView: View {
    public enum Tab: String, CaseIterable, Identifiable {
        case playback = "播放与画面"
        case subtitles = "音轨与字幕"
        case network = "服务器与跨设备同步"
        case shortcuts = "快捷键"
        case storage = "空间与缓存"
        case updates = "关于与更新"

        public var id: String { rawValue }

        var iconName: String {
            switch self {
            case .playback: return "display"
            case .subtitles: return "captions.bubble"
            case .network: return "server.rack"
            case .shortcuts: return "keyboard"
            case .storage: return "internaldrive"
            case .updates: return "arrow.triangle.2.circlepath.circle"
            }
        }
    }

    @ObservedObject public var coordinator: FramaAppCoordinator
    public var onCheckForSparkleUpdates: (() -> Void)?
    public var isStandaloneSettingsScene: Bool
    @Environment(\.dismiss) private var dismiss
    @State private var selectedTab: Tab = .playback
    @State private var showOpenSourceTechnicalDetails = false
    @State private var confirmMacClearOffline = false

    public init(
        coordinator: FramaAppCoordinator,
        onCheckForSparkleUpdates: (() -> Void)? = nil,
        isStandaloneSettingsScene: Bool = false
    ) {
        self.coordinator = coordinator
        self.onCheckForSparkleUpdates = onCheckForSparkleUpdates
        self.isStandaloneSettingsScene = isStandaloneSettingsScene
    }

    public var body: some View {
        HStack(spacing: 0) {
            // Left Native Settings Sidebar (214pt width guarantees single-line titles with zero CJK line-wraps!)
            VStack(alignment: .leading, spacing: 5) {
                if !isStandaloneSettingsScene {
                    Text("设置")
                        .font(.system(size: 15, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 10)
                        .padding(.bottom, 4)
                }

                ForEach(Tab.allCases) { tab in
                    let active = selectedTab == tab
                    Button {
                        selectedTab = tab
                    } label: {
                        HStack(spacing: 9) {
                            Image(systemName: tab.iconName)
                                .font(.system(size: 13.5, weight: .semibold))
                                .frame(width: 20)
                            Text(tab.rawValue)
                                .font(.system(size: 13, weight: active ? .semibold : .regular))
                                .lineLimit(1)
                            Spacer(minLength: 4)
                        }
                        .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                        .padding(.horizontal, 10)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(active ? Color.white.opacity(0.12) : Color.clear, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                    }
                    .obsidianRowButton()
                    .focusEffectDisabled()
                    .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                }
                Spacer()
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 18)
            .frame(width: 224)
            .background(
                ZStack {
                    MacNativeSidebarVibrancyView()
                    Rectangle().fill(ObsidianPalette.bgDeep.opacity(0.58))
                }
            )

            Rectangle().fill(ObsidianPalette.borderHairline).frame(width: 0.7)

            // Right Detail Pane (Authentic macOS System Settings Grouped Cards — aligned 18pt top baseline!)
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Text(selectedTab.rawValue)
                        .font(.system(size: 17.5, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(minHeight: 38, alignment: .leading)
                    Spacer()
                    if !isStandaloneSettingsScene {
                        Button("完成") { dismiss() }
                            .buttonStyle(.plain)
                            .focusEffectDisabled()
                            .font(.system(size: 13.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.ctaText)
                            .padding(.horizontal, 16)
                            .frame(minHeight: 34)
                            .background(ObsidianPalette.ctaFill, in: Capsule())
                            .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                }

                Divider().overlay(ObsidianPalette.borderHairline)

                ScrollView(.vertical, showsIndicators: false) {
                    VStack(alignment: .leading, spacing: 14) {
                        switch selectedTab {
                        case .playback:
                            if coordinator.isKidsModeActive {
                                kidsLockedPreferencesNotice
                            } else {
                            settingsGroupCard {
                                VStack(spacing: 0) {
                                    Toggle(
                                        isOn: Binding(
                                            get: { coordinator.autoSkipIntroEnabled },
                                            set: { coordinator.persistAutoSkipIntroPreference($0) }
                                        )
                                    ) {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text("自动跳过剧集片头")
                                                .obsidianFont(size: 13.5, weight: .medium, maxScale: 1.2)
                                                .foregroundStyle(ObsidianPalette.textPrimary)
                                            Text("跳过时在画面顶部显示可一键「撤销」提示")
                                                .obsidianFont(size: 11.5, maxScale: 1.2)
                                                .foregroundStyle(ObsidianPalette.textMuted)
                                        }
                                    }
                                    .toggleStyle(ObsidianSwitchToggleStyle())
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 6)

                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)

                                    Toggle(
                                        isOn: Binding(
                                            get: { coordinator.autoPlayNextEpisodeEnabled },
                                            set: { coordinator.persistAutoPlayNextEpisodePreference($0) }
                                        )
                                    ) {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text("剧集播完后自动连播下一集")
                                                .obsidianFont(size: 13.5, weight: .medium, maxScale: 1.2)
                                                .foregroundStyle(ObsidianPalette.textPrimary)
                                            Text("支持多季剧集跨季无缝衔接续播")
                                                .obsidianFont(size: 11.5, maxScale: 1.2)
                                                .foregroundStyle(ObsidianPalette.textMuted)
                                        }
                                    }
                                    .toggleStyle(ObsidianSwitchToggleStyle())
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 6)
                                }
                            }

                            settingsGroupCard {
                                VStack(spacing: 0) {
                                    HStack {
                                        Text("默认 HDR 色调映射")
                                            .obsidianFont(size: 13.5, maxScale: 1.2)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                        Spacer()
                                        Picker(
                                            "",
                                            selection: Binding(
                                                get: { coordinator.playerEngine.toneMappingMode },
                                                set: { coordinator.updateToneMappingPreference($0) }
                                            )
                                        ) {
                                            ForEach(FramaToneMappingMode.allCases) { mode in
                                                Text(mode.badgeLabel).tag(mode)
                                            }
                                        }
                                        .labelsHidden()
                                        .frame(width: 176)
                                    }
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: 48)

                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)

                                    HStack {
                                        Text("默认画面比例")
                                            .obsidianFont(size: 13.5, maxScale: 1.2)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                        Spacer()
                                        Picker(
                                            "",
                                            selection: Binding(
                                                get: { coordinator.playerEngine.aspectMode },
                                                set: { coordinator.updateAspectModePreference($0) }
                                            )
                                        ) {
                                            ForEach(FramaAspectMode.allCases) { mode in
                                                Text(mode.label).tag(mode)
                                            }
                                        }
                                        .labelsHidden()
                                        .frame(width: 176)
                                    }
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: 48)

                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)

                                    HStack(spacing: 12) {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text("海报墙卡片列宽比例")
                                                .obsidianFont(size: 13.5, weight: .medium, maxScale: 1.2)
                                                .foregroundStyle(ObsidianPalette.textPrimary)
                                            Text("调节每行海报紧凑度与封面尺寸")
                                                .obsidianFont(size: 11.5, maxScale: 1.2)
                                                .foregroundStyle(ObsidianPalette.textMuted)
                                        }
                                        Spacer()
                                        ObsidianSettingsSlider(
                                            value: $coordinator.posterColumnDensity,
                                            in: 0.85...1.20,
                                            step: 0.01,
                                            accessibilityTitle: "海报墙卡片列宽比例"
                                        )
                                        .frame(width: 136, height: 44)
                                        Text("\(Int((coordinator.posterColumnDensity * 100).rounded()))%")
                                            .font(.system(size: 12, weight: .semibold, design: .monospaced))
                                            .foregroundStyle(ObsidianPalette.textSecondary)
                                            .frame(width: 42, alignment: .trailing)
                                    }
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 6)
                                }
                            }
                            }

                            Text("支持 4K HDR10、HLG 与杜比视界扩展动态范围（EDR）色彩映射；播放期间自动保持显示器常亮，暂停或退出播放即刻释放系统休眠锁。")
                                .obsidianFont(size: 12, maxScale: 1.2)
                                .lineSpacing(3)
                                .foregroundStyle(ObsidianPalette.textMuted)
                                .padding(.horizontal, 4)

                        case .subtitles:
                            if coordinator.isKidsModeActive {
                                kidsLockedPreferencesNotice
                            } else {
                            settingsGroupCard {
                                VStack(spacing: 0) {
                                    HStack {
                                        Text("默认优先音轨语言")
                                            .obsidianFont(size: 13.5, maxScale: 1.2)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                        Spacer()
                                        Picker("", selection: $coordinator.preferredAudioLanguageCode) {
                                            Text("国语 / 中文优先").tag("chi")
                                            Text("粤语优先").tag("yue")
                                            Text("英语原声优先").tag("eng")
                                            Text("日语原声优先").tag("jpn")
                                        }
                                        .labelsHidden()
                                        .frame(width: 170)
                                    }
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)

                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)

                                    HStack {
                                        Text("默认优先字幕语言")
                                            .obsidianFont(size: 13.5, maxScale: 1.2)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                        Spacer()
                                        Picker("", selection: $coordinator.preferredSubtitleLanguageCode) {
                                            Text("简体中文 / 双语").tag("chi")
                                            Text("繁体中文").tag("zht")
                                            Text("English").tag("eng")
                                            Text("默认关闭字幕").tag("off")
                                        }
                                        .labelsHidden()
                                        .frame(width: 170)
                                    }
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)

                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)

                                    Toggle("为叠加字幕开启轻透暗底框（强高光雪景增强）", isOn: $coordinator.isSubtitleBackdropBoxEnabled)
                                        .obsidianFont(size: 13.5, maxScale: 1.2)
                                        .toggleStyle(ObsidianSwitchToggleStyle())
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .padding(.horizontal, 14)
                                        .padding(.vertical, 4)

                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)

                                    HStack(spacing: 12) {
                                        Text("默认字幕字号缩放")
                                            .obsidianFont(size: 13.5, maxScale: 1.2)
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
                                        .frame(width: 136, height: 44)
                                        Text("\(Int((coordinator.playerEngine.subtitleScale * 100).rounded()))%")
                                            .font(.system(size: 12, weight: .semibold, design: .monospaced))
                                            .foregroundStyle(ObsidianPalette.textSecondary)
                                            .frame(width: 42, alignment: .trailing)
                                    }
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: 48)
                                }
                            }
                            }

                            Text("完整呈现 MKV 内封字体与 ASS / SSA 双语排版特效。播放时可直接从 Finder 拖入 .ass 或 .srt 字幕文件，所挂载的字幕仅关联当前剧集，切换下一集时不会误串。")
                                .font(.system(size: 12))
                                .lineSpacing(3)
                                .foregroundStyle(ObsidianPalette.textMuted)
                                .padding(.horizontal, 4)

                        case .network:
                            settingsGroupCard {
                                VStack(alignment: .leading, spacing: 12) {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text("跟随系统网络与跨设备同步")
                                            .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                        Text("本机自动继承 macOS 系统网络与异地组网通道，无需单独设置代理。")
                                            .obsidianFont(size: 12, maxScale: 1.2)
                                            .foregroundStyle(ObsidianPalette.textMuted)
                                    }

                                    if !coordinator.isKidsModeActive {
                                        if !coordinator.servers.isEmpty {
                                            Divider().overlay(ObsidianPalette.borderHairline)
                                            VStack(spacing: 8) {
                                                ForEach(coordinator.servers) { srv in
                                                    HStack(spacing: 8) {
                                                        Circle()
                                                            .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                                            .frame(width: 7.5, height: 7.5)
                                                        Text(srv.name)
                                                            .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                                            .lineLimit(1)
                                                        Spacer()
                                                        if let ms = srv.latencyMs {
                                                            Text("\(ms) ms")
                                                                .font(.system(size: 11.5, weight: .medium, design: .monospaced))
                                                                .foregroundStyle(ObsidianPalette.watchedMint)
                                                        }
                                                        Button("线路测速…") {
                                                            dismiss()
                                                            NSApp.windows.first(where: { $0.canBecomeMain })?.makeKeyAndOrderFront(nil)
                                                            coordinator.openRouteManagement(for: srv.id)
                                                        }
                                                        .obsidianGlassButton()
                                                        .obsidianFont(size: 12, weight: .semibold, maxScale: 1.18)
                                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                                        .padding(.horizontal, 10)
                                                        .frame(minHeight: 30)
                                                        .background(ObsidianPalette.bgSurface, in: Capsule())
                                                    }
                                                }
                                            }
                                        }

                                        Divider().overlay(ObsidianPalette.borderHairline)

                                        HStack(spacing: 10) {
                                            Button {
                                                dismiss()
                                                NSApp.windows.first(where: { $0.canBecomeMain })?.makeKeyAndOrderFront(nil)
                                                coordinator.isPresentingAddServer = true
                                            } label: {
                                                Label("连接新服务器…", systemImage: "plus.circle")
                                                    .font(.system(size: 13, weight: .bold))
                                                    .foregroundStyle(ObsidianPalette.ctaText)
                                                    .padding(.horizontal, 16)
                                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                                    .background(ObsidianPalette.ctaFill, in: Capsule())
                                            }
                                            .buttonStyle(.plain)

                                            Button {
                                                dismiss()
                                                NSApp.windows.first(where: { $0.canBecomeMain })?.makeKeyAndOrderFront(nil)
                                                coordinator.openTvPushWizard()
                                            } label: {
                                                Label("跨设备配置备份 & 推送电视…", systemImage: "tv.and.mediabox")
                                                    .font(.system(size: 13, weight: .semibold))
                                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                                    .padding(.horizontal, 16)
                                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                                    .background(ObsidianPalette.bgSurface, in: Capsule())
                                            }
                                            .buttonStyle(.plain)
                                        }
                                    } else {
                                        Text("当前处于儿童模式，服务器管理与备份导入功能已由家长锁保护隐藏。")
                                            .font(.system(size: 12.5))
                                            .foregroundStyle(ObsidianPalette.watchedMint)
                                    }
                                }
                                .padding(14)
                            }

                        case .shortcuts:
                            settingsGroupCard {
                                VStack(spacing: 0) {
                                    shortcutRow("打开本机视频文件", "⌘O（支持直接拖入窗口播放）")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("播放 / 暂停", "Space（输入文字时自动防误触）")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("快退 / 快进 10 秒 · 单帧步进", "← / → · , / .")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("跳过剧集片头", "Tab（出现跳过提示时生效）")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("音量增减 / 静音", "↑ / ↓ / M")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("播放倍速微调 / 恢复 1.0× 原速", "[ / ] / 0")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("切换音轨 / 切换字幕 / 上一集 / 下一集", "A / S / P / N")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("字幕时间轴微调（-0.1s / +0.1s）", "Z / X")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("隐藏控制栏 / 切换全屏", "H / F 或 ⌃⌘F")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("窗口置顶 / 迷你悬浮小窗 / 无损截帧", "⌘⇧T / ⌘⇧M / ⌘S")
                                    Divider().overlay(ObsidianPalette.borderHairline).padding(.leading, 14)
                                    shortcutRow("快速搜索面板 / 连接服务器", "⌘K / ⌘N")
                                }
                            }

                        case .storage:
                            if coordinator.isKidsModeActive {
                                kidsLockedPreferencesNotice
                            } else {
                            settingsGroupCard {
                                VStack(alignment: .leading, spacing: 12) {
                                    Text("家长保护密码（存储在系统钥匙串，退出儿童模式时验证）")
                                        .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                    Button {
                                        dismiss()
                                        NSApp.windows.first(where: { $0.canBecomeMain })?.makeKeyAndOrderFront(nil)
                                        if coordinator.hasConfiguredParentalPin {
                                            coordinator.isPresentingChangeParentalPinSheet = true
                                        } else {
                                            coordinator.presentParentalPinSetup(enterKidsModeAfterSetup: false)
                                        }
                                    } label: {
                                        Label(
                                            coordinator.hasConfiguredParentalPin ? "修改家长保护密码…" : "设置家长保护密码…",
                                            systemImage: "lock.shield.fill"
                                        )
                                        .obsidianFont(size: 13, weight: .bold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.ctaText)
                                        .padding(.horizontal, 16)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(ObsidianPalette.ctaFill, in: Capsule())
                                    }
                                    .obsidianPrimaryCTAButton()

                                    Divider().overlay(ObsidianPalette.borderHairline)

                                    Text("海报与离线影片存储清理")
                                        .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                    HStack(spacing: 12) {
                                        Button("清理海报图片缓存") {
                                            Task {
                                                await OriginSafeImageLoader.shared.purgeAllCaches()
                                                coordinator.presentToast("已清理海报与剧照缓存")
                                            }
                                        }
                                        .obsidianGlassButton()
                                        .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .padding(.horizontal, 16)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(ObsidianPalette.bgSurface, in: Capsule())

                                        Button("清空当前空间离线影片") {
                                            confirmMacClearOffline = true
                                        }
                                        .obsidianGlassButton()
                                        .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.dangerRose)
                                        .padding(.horizontal, 16)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(ObsidianPalette.dangerRose.opacity(0.14), in: Capsule())
                                        .alert("确认清空当前空间离线缓存？", isPresented: $confirmMacClearOffline) {
                                            Button("清空离线影片", role: .destructive) {
                                                coordinator.offlineManager.clearProfileCache(profileId: coordinator.activeProfileID)
                                                coordinator.presentToast("已清空当前空间的离线缓存")
                                            }
                                            Button("取消", role: .cancel) {}
                                        } message: {
                                            Text("将删除当前空间已下载的全部离线影片文件，此操作不可恢复。")
                                        }
                                    }
                                }
                                .padding(14)
                            }
                            }

                        case .updates:
                            settingsGroupCard {
                                VStack(alignment: .leading, spacing: 12) {
                                    HStack {
                                        VStack(alignment: .leading, spacing: 4) {
                                            Text("Frama 帧影 · macOS v0.2.0")
                                                .font(.system(size: 15, weight: .bold))
                                                .foregroundStyle(ObsidianPalette.textPrimary)
                                            #if !FRAMA_MAC_APP_STORE
                                            Text("Apple Silicon & Intel 通用原生版 · 自动检查签名安全更新")
                                                .font(.system(size: 12.5))
                                                .foregroundStyle(ObsidianPalette.textSecondary)
                                            #else
                                            Text("Mac App Store 原生版本 · 由系统商店自动管理更新")
                                                .font(.system(size: 12.5))
                                                .foregroundStyle(ObsidianPalette.textSecondary)
                                            #endif
                                        }
                                        Spacer()
                                        #if !FRAMA_MAC_APP_STORE
                                        Button {
                                            if let onCheckForSparkleUpdates {
                                                onCheckForSparkleUpdates()
                                            } else {
                                                coordinator.presentToast("当前已是最新版本 v0.2.0")
                                            }
                                        } label: {
                                            Text("检查更新…")
                                                .font(.system(size: 13, weight: .bold))
                                                .foregroundStyle(ObsidianPalette.ctaText)
                                                .padding(.horizontal, 16)
                                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                                .background(ObsidianPalette.ctaFill, in: Capsule())
                                        }
                                        .buttonStyle(.plain)
                                        #endif
                                    }

                                    Divider().overlay(ObsidianPalette.borderHairline)

                                    Text("Frama 帧影遵循 MPL-2.0 开源许可协议，音视频解码组件遵循 LGPL-2.1+ / LGPL-3.0 开源许可。")
                                        .font(.system(size: 12.5))
                                        .foregroundStyle(ObsidianPalette.textSecondary)

                                    Button {
                                        showOpenSourceTechnicalDetails.toggle()
                                    } label: {
                                        HStack(spacing: 5) {
                                            Image(systemName: showOpenSourceTechnicalDetails ? "chevron.down" : "chevron.right")
                                                .font(.system(size: 10.5, weight: .bold))
                                            Text("查看开源许可与动态库替换说明")
                                                .font(.system(size: 12, weight: .semibold))
                                        }
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                        .higTouchTarget(minHeight: 36)
                                    }
                                    .buttonStyle(.plain)

                                    if showOpenSourceTechnicalDetails {
                                        Text("多媒体解码模块以独立动态共享库加载（应用包内 Frameworks/FramaMpvDynamic.framework，支持按 LGPL 条款自行替换同 ABI 兼容版本），完整第三方归属清单见包内 THIRD_PARTY_NOTICES.md。")
                                            .font(.system(size: 11.5))
                                            .foregroundStyle(ObsidianPalette.textMuted)
                                            .lineSpacing(3)
                                            .padding(10)
                                            .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                                    }
                                }
                                .padding(14)
                            }
                        }
                    }
                }
            }
            .padding(.horizontal, 22)
            .padding(.vertical, 18)
            .frame(maxWidth: .infinity, alignment: .topLeading)
        }
        .frame(minWidth: 700, idealWidth: 716, maxWidth: 840, minHeight: 448, idealHeight: 472)
        .background(ObsidianPalette.bgElevated)
    }

    private var kidsLockedPreferencesNotice: some View {
        settingsGroupCard {
            VStack(alignment: .leading, spacing: 10) {
                Label("儿童模式保护中 · 全局偏好已锁定", systemImage: "lock.shield.fill")
                    .obsidianFont(size: 14, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.watchedMint)
                Text("为防止误改全局播放、字幕与存储设置，相关选项已在儿童模式下锁定。家长验证退出后即可恢复完整管理。")
                    .obsidianFont(size: 12.5, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textSecondary)
                Button {
                    dismiss()
                    NSApp.windows.first(where: { $0.canBecomeMain })?.makeKeyAndOrderFront(nil)
                    coordinator.requestExitKidsModeWithParentalGate()
                } label: {
                    Text("家长验证退出儿童模式…")
                        .obsidianFont(size: 13, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .padding(.horizontal, 16)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.ctaFill, in: Capsule())
                }
                .obsidianPrimaryCTAButton()
            }
            .padding(14)
        }
    }

    private func settingsGroupCard<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        content()
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.75)
            )
    }

    private func shortcutRow(_ action: String, _ keys: String) -> some View {
        HStack {
            Text(action)
                .font(.system(size: 13))
                .foregroundStyle(ObsidianPalette.textSecondary)
            Spacer()
            Text(keys)
                .font(.system(size: 12.5, weight: .semibold, design: .monospaced))
                .foregroundStyle(ObsidianPalette.textPrimary)
        }
        .padding(.horizontal, 14)
        .frame(minHeight: 42)
    }
}

// MARK: - AppKit Window Chrome, Drag Region & Float-on-Top Configurator

struct MacWindowDragRegionView: NSViewRepresentable {
    func makeNSView(context: Context) -> DraggableTitleStripNSView {
        DraggableTitleStripNSView()
    }

    func updateNSView(_ nsView: DraggableTitleStripNSView, context: Context) {}

    final class DraggableTitleStripNSView: NSView {
        override var mouseDownCanMoveWindow: Bool { true }

        override func mouseDown(with event: NSEvent) {
            if event.clickCount == 2 {
                window?.zoom(nil)
            } else {
                window?.performDrag(with: event)
            }
        }
    }
}

struct MacWindowBridgeView: NSViewRepresentable {
    let isFloatOnTop: Bool
    let isMiniPlayerMode: Bool
    let allowsMiniPlayerWindowSize: Bool
    let hideTrafficLightsInCleanCinema: Bool
    var restoreStandardWindowTrigger: UInt64 = 0
    var consumeSuppressMiniRestoreAnimation: (() -> Bool)? = nil
    let onMainWindowClosing: (() -> Void)?

    final class Coordinator {
        weak var observedWindow: NSWindow?
        var closeObserver: NSObjectProtocol?
        var exitFullScreenObserver: NSObjectProtocol?
        var onClosing: (() -> Void)?
        var lastMiniPlayerState: Bool = false
        var lastRestoreTrigger: UInt64 = 0
        var latestMiniPlayerRequested: Bool = false
        var latestAllowsMiniSize: Bool = false
        var savedNormalWindowFrame: NSRect?
        var trafficLightAnimGeneration: UInt64 = 0
        var currentShouldHideTrafficLights: Bool = false

        deinit {
            if let closeObserver {
                NotificationCenter.default.removeObserver(closeObserver)
            }
            if let exitFullScreenObserver {
                NotificationCenter.default.removeObserver(exitFullScreenObserver)
            }
        }
    }

    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    func makeNSView(context: Context) -> NSView {
        let view = NSView(frame: .zero)
        context.coordinator.onClosing = onMainWindowClosing
        DispatchQueue.main.async {
            if let window = view.window {
                configure(window: window, coordinator: context.coordinator)
            }
        }
        return view
    }

    func updateNSView(_ nsView: NSView, context: Context) {
        context.coordinator.onClosing = onMainWindowClosing
        if let window = nsView.window {
            configure(window: window, coordinator: context.coordinator)
        }
    }

    private func configure(window: NSWindow, coordinator: Coordinator) {
        let shouldAnimate = !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion
        coordinator.latestMiniPlayerRequested = isMiniPlayerMode
        coordinator.latestAllowsMiniSize = allowsMiniPlayerWindowSize

        window.titlebarAppearsTransparent = true
        window.titleVisibility = .hidden
        window.styleMask.insert(.fullSizeContentView)
        window.isMovableByWindowBackground = false
        window.backgroundColor = NSColor(red: 0x07 / 255.0, green: 0x07 / 255.0, blue: 0x09 / 255.0, alpha: 1.0)
        // `isFloatOnTop` (`⌘⇧T`) pins current window size on top; `isMiniPlayerMode` (`⌘⇧M`) also floats on top AND resizes to 480x270!
        window.level = (isFloatOnTop || isMiniPlayerMode) ? .floating : .normal

        let targetMinSize = allowsMiniPlayerWindowSize
            ? NSSize(width: 360, height: 204)
            : NSSize(width: 960, height: 620)
        if window.contentMinSize != targetMinSize {
            window.contentMinSize = targetMinSize
            if !allowsMiniPlayerWindowSize && !window.styleMask.contains(.fullScreen) {
                if let saved = coordinator.savedNormalWindowFrame {
                    coordinator.savedNormalWindowFrame = nil
                    coordinator.lastMiniPlayerState = false
                    window.setFrame(saved, display: true, animate: shouldAnimate)
                } else {
                    let current = window.frame
                    if current.width < 960 || current.height < 620 {
                        let restoredW = max(960, current.width)
                        let restoredH = max(620, current.height)
                        let newFrame = NSRect(
                            x: current.origin.x,
                            y: current.origin.y - (restoredH - current.height),
                            width: restoredW,
                            height: restoredH
                        )
                        window.setFrame(newFrame, display: true, animate: shouldAnimate)
                    }
                }
            }
        }

        if coordinator.lastMiniPlayerState != isMiniPlayerMode {
            coordinator.lastMiniPlayerState = isMiniPlayerMode
            let skipFrameRestore = (!isMiniPlayerMode && (consumeSuppressMiniRestoreAnimation?() ?? false))
            if !skipFrameRestore && !window.styleMask.contains(.fullScreen) && window.isVisible {
                if isMiniPlayerMode && allowsMiniPlayerWindowSize {
                    if window.frame.width >= 660 {
                        coordinator.savedNormalWindowFrame = window.frame
                    }
                    let screenRect = (window.screen ?? NSScreen.main)?.visibleFrame
                        ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
                    let miniW: CGFloat = 480
                    let miniH: CGFloat = 270
                    let targetFrame = NSRect(
                        x: screenRect.maxX - miniW - 24,
                        y: screenRect.minY + 24,
                        width: miniW,
                        height: miniH
                    )
                    window.setFrame(targetFrame, display: true, animate: shouldAnimate)
                } else if !isMiniPlayerMode, let saved = coordinator.savedNormalWindowFrame {
                    coordinator.savedNormalWindowFrame = nil
                    window.setFrame(saved, display: true, animate: shouldAnimate)
                }
            }
        }

        if coordinator.lastRestoreTrigger != restoreStandardWindowTrigger {
            coordinator.lastRestoreTrigger = restoreStandardWindowTrigger
            if !window.styleMask.contains(.fullScreen) && window.isVisible && (window.frame.width < 960 || window.frame.height < 620) {
                let target = coordinator.savedNormalWindowFrame ?? {
                    let screenRect = (window.screen ?? NSScreen.main)?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
                    let w: CGFloat = min(1280, screenRect.width - 48)
                    let h: CGFloat = min(760, screenRect.height - 48)
                    return NSRect(
                        x: screenRect.midX - w * 0.5,
                        y: screenRect.midY - h * 0.5,
                        width: w,
                        height: h
                    )
                }()
                coordinator.savedNormalWindowFrame = nil
                window.setFrame(target, display: true, animate: shouldAnimate)
            }
        }

        // Generation-guarded traffic-light fade (`[C9-P1-05]`, `[B9-P2-02]`):
        // prevents a stale 220ms fade-out `completionHandler` from permanently hiding resurrected traffic lights!
        if coordinator.currentShouldHideTrafficLights != hideTrafficLightsInCleanCinema {
            coordinator.currentShouldHideTrafficLights = hideTrafficLightsInCleanCinema
            coordinator.trafficLightAnimGeneration &+= 1
            let capturedGen = coordinator.trafficLightAnimGeneration
            let targetAlpha: CGFloat = hideTrafficLightsInCleanCinema ? 0.0 : 1.0
            for btnType in [NSWindow.ButtonType.closeButton, .miniaturizeButton, .zoomButton] {
                guard let btn = window.standardWindowButton(btnType) else { continue }
                if !hideTrafficLightsInCleanCinema {
                    btn.isHidden = false
                }
                if !shouldAnimate {
                    btn.alphaValue = targetAlpha
                    btn.isHidden = hideTrafficLightsInCleanCinema
                } else {
                    NSAnimationContext.runAnimationGroup { ctx in
                        ctx.duration = 0.20
                        ctx.timingFunction = CAMediaTimingFunction(name: .easeInEaseOut)
                        btn.animator().alphaValue = targetAlpha
                    } completionHandler: { [weak coordinator, weak btn] in
                        guard let coordinator, let btn, coordinator.trafficLightAnimGeneration == capturedGen else { return }
                        btn.isHidden = coordinator.currentShouldHideTrafficLights
                    }
                }
            }
        }

        if coordinator.observedWindow !== window {
            if let oldObs = coordinator.closeObserver {
                NotificationCenter.default.removeObserver(oldObs)
            }
            if let oldFS = coordinator.exitFullScreenObserver {
                NotificationCenter.default.removeObserver(oldFS)
            }
            coordinator.observedWindow = window
            coordinator.closeObserver = NotificationCenter.default.addObserver(
                forName: NSWindow.willCloseNotification,
                object: window,
                queue: .main
            ) { [weak coordinator] _ in
                coordinator?.onClosing?()
            }
            coordinator.exitFullScreenObserver = NotificationCenter.default.addObserver(
                forName: NSWindow.didExitFullScreenNotification,
                object: window,
                queue: .main
            ) { [weak coordinator, weak window] _ in
                guard let coordinator, let window else { return }
                let animateRestore = !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion
                if (!coordinator.latestMiniPlayerRequested || !coordinator.latestAllowsMiniSize),
                   let saved = coordinator.savedNormalWindowFrame
                {
                    coordinator.savedNormalWindowFrame = nil
                    window.setFrame(saved, display: true, animate: animateRestore)
                }
            }
        }
    }
}

private struct MacNativeSidebarVibrancyView: NSViewRepresentable {
    func makeNSView(context: Context) -> NSVisualEffectView {
        let v = NSVisualEffectView()
        v.material = .sidebar
        v.blendingMode = .behindWindow
        v.state = .active
        return v
    }

    func updateNSView(_ nsView: NSVisualEffectView, context: Context) {
        nsView.material = .sidebar
        nsView.blendingMode = .behindWindow
    }
}
#endif
