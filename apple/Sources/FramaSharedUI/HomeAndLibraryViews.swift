import Foundation
import FramaCoreKit
import SwiftUI

// MARK: - Immersive Cinema Home View (Full-Bleed Hero + Continue Watching + Categorized Shelves)

private struct HomeScrollOffsetKey: PreferenceKey {
    static let defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = nextValue()
    }
}

public struct CinemaHomeView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    public let isCompactMobile: Bool
    public let isIPadSplitLayout: Bool

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var heroIndex: Int = 0
    @State private var isHeroHovered: Bool = false

    public init(
        coordinator: FramaAppCoordinator,
        isCompactMobile: Bool = false,
        isIPadSplitLayout: Bool = false
    ) {
        self.coordinator = coordinator
        self.isCompactMobile = isCompactMobile
        self.isIPadSplitLayout = isIPadSplitLayout
    }

    public var body: some View {
        #if os(macOS)
        let showHomeIndicators = true
        #else
        let showHomeIndicators = false
        #endif
        return GeometryReader { pageGeo in
            let viewportW = max(320, pageGeo.size.width)
            let resolvedHeroH = resolvedHeroStageHeight(viewportHeight: pageGeo.size.height)
            ScrollView(.vertical, showsIndicators: showHomeIndicators) {
                VStack(alignment: .leading, spacing: isCompactMobile ? 24 : 32) {
                    if !coordinator.heroItems.isEmpty {
                        let safeIdx = min(max(0, heroIndex), coordinator.heroItems.count - 1)
                        #if os(iOS)
                        if coordinator.heroItems.count > 1 {
                            TabView(selection: $heroIndex) {
                                ForEach(Array(coordinator.heroItems.enumerated()), id: \.element.id) { idx, item in
                                    heroStage(
                                        item: item,
                                        viewportWidth: viewportW,
                                        stageHeight: resolvedHeroH,
                                        totalCount: coordinator.heroItems.count,
                                        activeIdx: idx,
                                        usesNativePagingContainer: true
                                    )
                                    .tag(idx)
                                }
                            }
                            .tabViewStyle(.page(indexDisplayMode: .never))
                            .frame(width: viewportW, height: resolvedHeroH)
                        } else {
                            heroStage(item: coordinator.heroItems[safeIdx], viewportWidth: viewportW, stageHeight: resolvedHeroH, totalCount: 1, activeIdx: 0)
                        }
                        #else
                        heroStage(item: coordinator.heroItems[safeIdx], viewportWidth: viewportW, stageHeight: resolvedHeroH, totalCount: coordinator.heroItems.count, activeIdx: safeIdx)
                        #endif
                    } else if coordinator.isLoadingCatalog {
                    ObsidianHomeLoadingSkeletonView(isCompactMobile: isCompactMobile, horizontalInset: horizontalInset)
                } else {
                    Spacer().frame(height: isCompactMobile ? 62 : 56)
                }

                // Visible Error / Recovery Banner (Nielsen #1 & #9: never silently swallow server/auth failures!)
                if let err = coordinator.statusErrorMessage, !err.isEmpty {
                    let isAuthExpired = (coordinator.requiresReauthenticationServerID != nil)
                    ServerStatusErrorBanner(
                        message: err,
                        isLoading: coordinator.isLoadingCatalog,
                        isAuthExpired: isAuthExpired,
                        onRetry: {
                            Task { await coordinator.reloadLiveServersAndHome() }
                        },
                        onSwitchRoute: {
                            coordinator.openRouteManagement()
                        },
                        onReauthenticate: isAuthExpired ? {
                            coordinator.openReauthenticationSheet()
                        } : nil
                    )
                    .padding(.horizontal, horizontalInset)
                }

                let completedOffline = coordinator.visibleDownloads.filter { $0.state == .completed }
                if (!coordinator.offlineManager.isNetworkReachable || coordinator.statusErrorMessage != nil) && !completedOffline.isEmpty {
                    VStack(alignment: .leading, spacing: 12) {
                        sectionHeader(
                            title: "本机离线影片",
                            subtitle: "无需网络即可原画播放",
                            actionTitle: "管理缓存",
                            onAction: { coordinator.openDownloadsSection() }
                        )
                        ScrollView(.horizontal, showsIndicators: false) {
                            LazyHStack(spacing: 14) {
                                ForEach(completedOffline) { entry in
                                    Button {
                                        Task { await coordinator.playOfflineEntry(entry) }
                                    } label: {
                                        HStack(spacing: 12) {
                                            FramaArtworkView(
                                                artworkSource: entry.posterArtwork,
                                                role: .poster,
                                                authContext: coordinator.activeAuthContext,
                                                expectedServerID: entry.serverId,
                                                fallbackTitle: entry.title
                                            )
                                            .frame(width: 48, height: 72)
                                            .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))

                                            VStack(alignment: .leading, spacing: 3) {
                                                Text(entry.title)
                                                    .font(.system(size: 14, weight: .bold))
                                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                                    .lineLimit(1)
                                                Text(entry.subtitle)
                                                    .font(.system(size: 12))
                                                    .foregroundStyle(ObsidianPalette.textSecondary)
                                                    .lineLimit(1)
                                                Label("离线播放 · \(entry.formattedSize)", systemImage: "play.circle.fill")
                                                    .font(.system(size: 11.5, weight: .semibold))
                                                    .foregroundStyle(ObsidianPalette.watchedMint)
                                            }
                                            Spacer(minLength: 4)
                                        }
                                        .padding(10)
                                        .frame(width: isCompactMobile ? 248 : 276)
                                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 13, style: .continuous))
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 13, style: .continuous)
                                                .strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8)
                                        )
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                            .padding(.horizontal, horizontalInset)
                        }
                    }
                }

                // Kids Mode gentle status pill ONLY when Kids Mode is active (omitted on iPad Split where sidebar already carries protection card!)
                if coordinator.isKidsModeActive && !isIPadSplitLayout {
                    HStack(spacing: 10) {
                        Image(systemName: "figure.and.child.holdinghands")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.watchedMint)
                        Text("儿童模式保护中 · 已仅显示合家欢内容并隔离搜索与缓存")
                            .font(.system(size: 13, weight: .medium))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .lineLimit(2)
                        Spacer()
                        Button {
                            coordinator.requestExitKidsModeWithParentalGate()
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: "lock.shield")
                                    .font(.system(size: 11.5, weight: .semibold))
                                Text("家长验证退出")
                                    .font(.system(size: 12.5, weight: .semibold))
                            }
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 7)
                            .background(Color.white.opacity(0.12), in: Capsule())
                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.7))
                            .higTouchTarget(minWidth: 104, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 8)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8)
                    )
                    .padding(.horizontal, horizontalInset)
                }

                if !coordinator.continueWatchingItems.isEmpty {
                    let cwSpacing: CGFloat = 16
                    let cwCardWidth: CGFloat = {
                        if isCompactMobile { return 248 }
                        let usable = max(360, viewportW - horizontalInset * 2)
                        let cwCount = coordinator.continueWatchingItems.count
                        // Flush-align 4-card desktop Continue Watching row right edge with the 6-card poster shelf below (`[B-P2-01]`)!
                        if cwCount >= 3 && cwCount <= 4 {
                            let exactFit = floor((usable - cwSpacing * CGFloat(cwCount - 1)) / CGFloat(cwCount))
                            return min(296, max(240, exactFit))
                        }
                        return 276
                    }()
                    VStack(alignment: .leading, spacing: 12) {
                        sectionHeader(title: "继续观看", subtitle: "跨设备播放进度自动同步")
                        ScrollView(.horizontal, showsIndicators: false) {
                            LazyHStack(alignment: .top, spacing: cwSpacing) {
                                ForEach(coordinator.continueWatchingItems) { item in
                                    ContinueWatchingCard(
                                        item: item,
                                        authContext: coordinator.activeAuthContext,
                                        cardWidth: cwCardWidth,
                                        onResumePlay: {
                                            Task { await coordinator.startPlayback(item: item) }
                                        },
                                        onOpenDetail: {
                                            coordinator.openDetail(for: item)
                                        },
                                        onRestartFromBeginning: {
                                            Task { await coordinator.startPlayback(item: item, restartFromZero: true) }
                                        },
                                        onMarkWatched: {
                                            coordinator.toggleWatched(itemID: item.id)
                                        }
                                    )
                                }
                            }
                            .padding(.horizontal, horizontalInset)
                        }
                    }
                }

                if !coordinator.movieItems.isEmpty {
                    let movieAction = (coordinator.activeServer?.isLiveCoreAccount == true)
                        ? "查看全部"
                        : "全部 \(coordinator.movieItems.count) 部"
                    posterShelf(
                        title: "电影",
                        actionTitle: movieAction,
                        viewportWidth: viewportW,
                        onAction: { coordinator.selectedSection = .movies },
                        items: coordinator.movieItems
                    )
                }

                if !coordinator.seriesItems.isEmpty {
                    let seriesAction = (coordinator.activeServer?.isLiveCoreAccount == true)
                        ? "查看全部"
                        : "全部 \(coordinator.seriesItems.count) 部"
                    posterShelf(
                        title: "剧集与纪实",
                        actionTitle: seriesAction,
                        viewportWidth: viewportW,
                        onAction: { coordinator.selectedSection = .series },
                        items: coordinator.seriesItems
                    )
                }

                if coordinator.visibleItems.isEmpty && !coordinator.isLoadingCatalog {
                    VStack(spacing: 18) {
                        if coordinator.isKidsModeActive {
                            Image(systemName: "figure.and.child.holdinghands")
                                .font(.system(size: 40, weight: .light))
                                .foregroundStyle(ObsidianPalette.watchedMint)
                        } else {
                            FramaBrandMark(size: 68)
                                .shadow(color: Color.black.opacity(0.45), radius: 16, x: 0, y: 8)
                        }
                        Text(coordinator.isKidsModeActive ? "当前片库暂无合家欢影片" : "欢迎使用 Frama 帧影")
                            .obsidianFont(size: 22, weight: .bold, relativeTo: .title2, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Text(
                            coordinator.isKidsModeActive
                                ? "儿童模式已自动过滤未分级或非合家欢影片。如需访问完整片库或切换媒体服务器，请由家长验证后退出儿童模式。"
                                : "连接您的 Emby、Jellyfin、Plex 或飞牛影视服务器，自动发现局域网设备并跨端同步观看进度。"
                        )
                        .obsidianFont(size: 14, maxScale: 1.25)
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .multilineTextAlignment(.center)
                        .frame(maxWidth: 440)

                        if coordinator.isKidsModeActive {
                            Button {
                                coordinator.requestExitKidsModeWithParentalGate()
                            } label: {
                                Text("家长验证退出儿童模式")
                                    .obsidianFont(size: 14, weight: .bold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.ctaText)
                                    .padding(.horizontal, 22)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.ctaFill, in: Capsule())
                            }
                            .obsidianPrimaryCTAButton()
                        } else {
                            HStack(spacing: 12) {
                                Button {
                                    coordinator.isPresentingAddServer = true
                                } label: {
                                    Label("连接媒体服务器", systemImage: "plus")
                                        .obsidianFont(size: 14, weight: .bold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.ctaText)
                                        .padding(.horizontal, 22)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(ObsidianPalette.ctaFill, in: Capsule())
                                }
                                .obsidianPrimaryCTAButton()

                                Button {
                                    coordinator.openBackupImportWizard()
                                } label: {
                                    Text("导入配置备份")
                                        .obsidianFont(size: 14, weight: .semibold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .padding(.horizontal, 18)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(ObsidianPalette.bgElevated, in: Capsule())
                                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                                }
                                .obsidianGlassButton()
                            }

                            #if os(macOS)
                            Text("也可按 ⌘O 或直接将本地影片文件拖入窗口立即播放")
                                .obsidianFont(size: 12.5, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.textMuted)
                                .padding(.top, 2)
                            #endif
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.horizontal, horizontalInset)
                    .padding(.vertical, isCompactMobile ? 72 : 112)
                }

                Spacer(minLength: isCompactMobile ? 128 : 48)
                }
                .background(alignment: .top) {
                    // Mount scroll offset probe as zero-layout-impact `.background` so `VStack(spacing: 24/32)`
                    // NEVER inserts a pure-black top band above the full-bleed Hero (`[A9-P1-01]`)!
                    GeometryReader { scrollGeo in
                        Color.clear.preference(
                            key: HomeScrollOffsetKey.self,
                            value: max(0, -scrollGeo.frame(in: .named("homeScrollSpace")).minY)
                        )
                    }
                    .frame(height: 0)
                }
                .frame(width: viewportW, alignment: .leading)
            }
            .coordinateSpace(name: "homeScrollSpace")
            .onPreferenceChange(HomeScrollOffsetKey.self) { offset in
                #if os(macOS)
                let pastHeader = offset > 110
                if coordinator.isMacHeroScrolledPastHeader != pastHeader {
                    coordinator.isMacHeroScrolledPastHeader = pastHeader
                }
                #endif
            }
            .refreshable {
                await coordinator.reloadLiveServersAndHome()
            }
            .ignoresSafeArea(edges: .top)
            .background(ObsidianPalette.bgDeep)
        }
        .onChange(of: coordinator.activeServerID) { _, _ in
            heroIndex = 0
        }
        .onChange(of: coordinator.isKidsModeActive) { _, _ in
            heroIndex = 0
        }
    }

    private var horizontalInset: CGFloat {
        isCompactMobile ? 16 : 28
    }

    private func resolvedHeroStageHeight(viewportHeight: CGFloat) -> CGFloat {
        if isCompactMobile { return 396 }
        if isIPadSplitLayout { return 348 }
        return min(432, max(356, (viewportHeight * 0.46).rounded()))
    }

    private func heroStage(
        item: CinemaCatalogItem,
        viewportWidth: CGFloat,
        stageHeight: CGFloat,
        totalCount: Int,
        activeIdx: Int,
        usesNativePagingContainer: Bool = false
    ) -> some View {
        let rawHeroArt = item.backdropArtwork ?? item.posterArtwork
        let isPortraitFallback = (rawHeroArt?.contains("poster-") == true || item.backdropArtwork == item.posterArtwork)
        return ZStack(alignment: .bottomLeading) {
            FramaArtworkView(
                artworkSource: rawHeroArt,
                role: .backdrop,
                authContext: coordinator.activeAuthContext,
                expectedServerID: item.serverId,
                fallbackTitle: item.title,
                focalAlignment: isPortraitFallback ? .center : .top,
                focalVerticalUnit: isPortraitFallback ? 0.30 : nil
            )
            .frame(width: viewportWidth, height: stageHeight)
            .clipped()

            // Natural dissolve into #070709 leaving center artwork luminous and clear
            LinearGradient(
                stops: [
                    .init(color: Color.black.opacity(0.34), location: 0.0),
                    .init(color: Color.clear, location: 0.28),
                    .init(color: ObsidianPalette.bgDeep.opacity(0.76), location: 0.78),
                    .init(color: ObsidianPalette.bgDeep, location: 1.0),
                ],
                startPoint: .top,
                endPoint: .bottom
            )
            .allowsHitTesting(false)

            VStack(alignment: .leading, spacing: 11) {
                HStack(spacing: 8) {
                    if let hdr = item.hdrBadge {
                        Text(hdr)
                            .font(.system(size: 10.5, weight: .bold, design: .rounded))
                            .tracking(0.3)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3.5)
                            .background(
                                Color(red: 10 / 255.0, green: 10 / 255.0, blue: 14 / 255.0).opacity(0.80),
                                in: RoundedRectangle(cornerRadius: 6, style: .continuous)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: 6, style: .continuous)
                                    .strokeBorder(Color.white.opacity(0.22), lineWidth: 0.7)
                            )
                    }
                    let ratingSuffix = item.communityRating > 0.05 ? " · ★ \(String(format: "%.1f", item.communityRating))" : ""
                    Text("\(String(item.year)) · \(item.genres.joined(separator: " / "))\(ratingSuffix)")
                        .font(.system(size: 12.5, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.94))
                        .monospacedDigit()
                        .lineLimit(1)
                        .cinemaDualTextShadow()
                }

                Text(item.title)
                    .obsidianFont(size: isCompactMobile ? 25 : 34, weight: .bold, relativeTo: .largeTitle, maxScale: 1.22)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .lineLimit(2)
                    .frame(maxWidth: 640, alignment: .leading)
                    .cinemaDualTextShadow()

                Text(item.tagline.isEmpty ? item.overview : item.tagline)
                    .obsidianFont(size: isCompactMobile ? 13.5 : 15, weight: .regular, relativeTo: .subheadline, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.88))
                    .lineLimit(2)
                    .frame(maxWidth: 580, alignment: .leading)
                    .cinemaDualTextShadow()

                HStack(spacing: 12) {
                    // Single Primary CTA — Pure White Capsule (#FFFFFF / #08080A) locked to DESIGN_SYSTEM.md!
                    Button {
                        Task { await coordinator.startPlayback(item: item) }
                    } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "play.fill")
                                .font(.system(size: 13.5, weight: .bold))
                            Text(item.resumePositionSec > 30 && !item.isWatched ? "继续播放" : "立即播放")
                                .obsidianFont(size: 14.5, weight: .bold, maxScale: 1.2)
                        }
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .padding(.horizontal, isCompactMobile ? 18 : 22)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.ctaFill, in: Capsule())
                        .shadow(color: Color.black.opacity(0.35), radius: 10, x: 0, y: 4)
                    }
                    .obsidianPrimaryCTAButton()
                    .fixedSize(horizontal: true, vertical: false)

                    // Secondary Detail Button
                    Button {
                        coordinator.openDetail(for: item)
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "info.circle")
                                .font(.system(size: 14, weight: .semibold))
                            Text("详情")
                                .obsidianFont(size: 14, weight: .semibold, maxScale: 1.2)
                        }
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, isCompactMobile ? 15 : 18)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                    }
                    .obsidianGlassButton()
                    .fixedSize(horizontal: true, vertical: false)

                    // Favorite Heart Button (#FF5B6E Coral Rose + 0.30 rose border when active)
                    Button {
                        coordinator.toggleFavorite(itemID: item.id)
                    } label: {
                        Image(systemName: item.isFavorite ? "heart.fill" : "heart")
                            .font(.system(size: 15.5, weight: .semibold))
                            .foregroundStyle(item.isFavorite ? ObsidianPalette.favoriteRose : ObsidianPalette.textPrimary)
                            .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                            .background(.ultraThinMaterial, in: Circle())
                            .overlay(
                                Circle().strokeBorder(
                                    item.isFavorite ? ObsidianPalette.favoriteRose.opacity(0.30) : ObsidianPalette.borderGlassHighlight,
                                    lineWidth: 0.9
                                )
                            )
                    }
                    .obsidianGlassButton()
                    .help(item.isFavorite ? "取消收藏" : "加入收藏")
                    .accessibilityLabel(item.isFavorite ? "取消收藏" : "加入收藏")

                    Spacer(minLength: 4)

                    if totalCount > 1 && !isCompactMobile {
                        heroCarouselDots(totalCount: totalCount, activeIdx: activeIdx)
                    }
                }
                .padding(.top, 4)

                // On compact iPhone width (375..430pt), place compact carousel dots cleanly below CTA row so
                // multiple Hero items NEVER push the HStack wider than screen width and clip left/right text!
                if totalCount > 1 && isCompactMobile {
                    HStack {
                        Spacer(minLength: 0)
                        heroCarouselDots(totalCount: totalCount, activeIdx: activeIdx)
                        Spacer(minLength: 0)
                    }
                    .padding(.top, 2)
                }
            }
            .padding(.horizontal, horizontalInset)
            .padding(.bottom, isCompactMobile ? 10 : 16)
            .frame(width: viewportWidth, alignment: .leading)
        }
        .frame(width: viewportWidth, height: stageHeight)
        .clipped()
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: activeIdx)
        .overlay {
            if !isCompactMobile && totalCount > 1 && isHeroHovered {
                HStack {
                    Button {
                        heroIndex = (activeIdx - 1 + totalCount) % totalCount
                    } label: {
                        Image(systemName: "chevron.left")
                            .font(.system(size: 14, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: 38, height: 38)
                            .background(.ultraThinMaterial, in: Circle())
                            .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                            .higTouchTarget()
                    }
                    .obsidianGlassButton()
                    .accessibilityLabel("上一部焦点推荐")

                    Spacer()

                    Button {
                        heroIndex = (activeIdx + 1) % totalCount
                    } label: {
                        Image(systemName: "chevron.right")
                            .font(.system(size: 14, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: 38, height: 38)
                            .background(.ultraThinMaterial, in: Circle())
                            .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                            .higTouchTarget()
                    }
                    .obsidianGlassButton()
                    .accessibilityLabel("下一部焦点推荐")
                }
                .padding(.horizontal, 18)
            }
        }
        .onHover { isHeroHovered = $0 }
        .modifier(
            HeroHorizontalSwipeFallbackModifier(
                isEnabled: !usesNativePagingContainer && totalCount > 1,
                onNext: { heroIndex = (activeIdx + 1) % totalCount },
                onPrev: { heroIndex = (activeIdx - 1 + totalCount) % totalCount }
            )
        )
    }

    private func heroCarouselDots(totalCount: Int, activeIdx: Int) -> some View {
        // Compact pill indicator with >= 44pt vertical touch target on the whole capsule (prevents N * 44pt
        // horizontal explosion on iPhone while keeping single-tap cycling accessible and HIG compliant!)
        let displayCount = min(totalCount, 7)
        let activeDisplayIdx = activeIdx % max(1, displayCount)
        return Button {
            heroIndex = (activeIdx + 1) % max(1, totalCount)
        } label: {
            HStack(spacing: 7) {
                ForEach(0..<displayCount, id: \.self) { dot in
                    Capsule()
                        .fill(dot == activeDisplayIdx ? Color.white : Color.white.opacity(0.36))
                        .frame(width: dot == activeDisplayIdx ? 18 : 6.5, height: 6)
                }
            }
            .padding(.horizontal, 12)
            .frame(height: 24)
            .background(Color.black.opacity(0.32), in: Capsule())
            .overlay(Capsule().strokeBorder(Color.white.opacity(0.14), lineWidth: 0.6))
            .frame(minHeight: ObsidianMetrics.minTouchTarget)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("切换焦点推荐，当前第 \(activeIdx + 1) / \(totalCount) 部")
    }

    private func sectionHeader(title: String, subtitle: String? = nil, actionTitle: String? = nil, onAction: (() -> Void)? = nil) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Text(title)
                .obsidianFont(size: isCompactMobile ? 18.5 : 20.5, weight: .bold, relativeTo: .title3, maxScale: 1.22)
                .foregroundStyle(ObsidianPalette.textPrimary)

            if let subtitle, !isCompactMobile {
                Text(subtitle)
                    .obsidianFont(size: 12.5, weight: .regular, maxScale: 1.18)
                    .foregroundStyle(ObsidianPalette.textMuted)
            }

            Spacer()

            if let actionTitle, let onAction {
                Button(action: onAction) {
                    HStack(spacing: 3) {
                        Text(actionTitle)
                            .obsidianFont(size: 13, weight: .semibold, maxScale: 1.18)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 11, weight: .semibold))
                    }
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .higTouchTarget(minWidth: 68, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
            }
        }
        .padding(.horizontal, horizontalInset)
    }

    private func posterShelf(
        title: String,
        actionTitle: String,
        viewportWidth: CGFloat,
        onAction: @escaping () -> Void,
        items: [CinemaCatalogItem]
    ) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            sectionHeader(title: title, actionTitle: actionTitle, onAction: onAction)

            let spacing: CGFloat = isCompactMobile ? 12 : 18
            let cardWidth: CGFloat = {
                if isCompactMobile {
                    return 132
                }
                let usable = max(360, viewportWidth - horizontalInset * 2)
                let baseCard = CGFloat(164.0 * coordinator.posterColumnDensity)
                let idealCols = max(4, Int(((usable + spacing) / (baseCard + spacing)).rounded()))
                if items.count >= 4 && items.count <= idealCols {
                    // Flush-align right edge cleanly with section header action (zero ragged 96pt dead black gap `[B-P2-01]`)!
                    let exactFit = floor((usable - spacing * CGFloat(items.count - 1)) / CGFloat(items.count))
                    return min(baseCard * 1.26, max(144, exactFit))
                }
                let peekCols = max(4, Int(floor((usable - 34 + spacing) / (baseCard + spacing))))
                let peekFit = floor((usable - 34 - spacing * CGFloat(peekCols)) / CGFloat(peekCols))
                return min(baseCard * 1.15, max(144, peekFit))
            }()
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: spacing) {
                    ForEach(items) { item in
                        CinemaPosterCard(
                            item: item,
                            authContext: coordinator.activeAuthContext,
                            isDownloaded: coordinator.offlineManager.isDownloaded(
                                serverId: item.serverId,
                                itemId: item.id,
                                profileId: coordinator.activeProfileID,
                                isKidsMode: coordinator.isKidsModeActive
                            ),
                            compactMobileTitle: isCompactMobile,
                            onOpenDetail: { coordinator.openDetail(for: item) },
                            onQuickPlay: { Task { await coordinator.startPlayback(item: item) } },
                            onToggleFavorite: { coordinator.toggleFavorite(itemID: item.id) },
                            onToggleWatched: { coordinator.toggleWatched(itemID: item.id) },
                            onDownload: { coordinator.downloadToOfflineCache(item: item) }
                        )
                        .frame(width: cardWidth)
                    }
                }
                .padding(.horizontal, horizontalInset)
            }
        }
    }
}

// MARK: - Actionable Server / Network Recovery Banner

public struct ServerStatusErrorBanner: View {
    public let message: String
    public let isLoading: Bool
    public let isAuthExpired: Bool
    public let onRetry: () -> Void
    public let onSwitchRoute: () -> Void
    public let onReauthenticate: (() -> Void)?

    public init(
        message: String,
        isLoading: Bool,
        isAuthExpired: Bool = false,
        onRetry: @escaping () -> Void,
        onSwitchRoute: @escaping () -> Void,
        onReauthenticate: (() -> Void)? = nil
    ) {
        self.message = message
        self.isLoading = isLoading
        self.isAuthExpired = isAuthExpired
        self.onRetry = onRetry
        self.onSwitchRoute = onSwitchRoute
        self.onReauthenticate = onReauthenticate
    }

    public var body: some View {
        // Adaptive layout prevents iPhone 375–402pt narrow screens from squeezing text to 5 chars/line (`[A-P1-04]`)!
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) {
                bannerHeaderContent
                Spacer(minLength: 8)
                bannerActionButtons(stretchEqual: false)
            }
            VStack(alignment: .leading, spacing: 12) {
                bannerHeaderContent
                bannerActionButtons(stretchEqual: true)
            }
        }
        .padding(14)
        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .strokeBorder(ObsidianPalette.dangerRose.opacity(0.42), lineWidth: 0.9)
        )
    }

    private var bannerHeaderContent: some View {
        HStack(alignment: .top, spacing: 11) {
            Image(systemName: isAuthExpired ? "key.slash.fill" : "wifi.exclamationmark")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(isAuthExpired ? ObsidianPalette.accentGold : ObsidianPalette.dangerRose)
                .padding(.top, 2)

            VStack(alignment: .leading, spacing: 3) {
                Text(isAuthExpired ? "登录凭证已过期" : "服务器连接异常")
                    .obsidianFont(size: 13.5, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                Text(isAuthExpired ? "无需删除服务器，重新验证账号即可恢复片库并保留全部备用线路。" : message)
                    .obsidianFont(size: 12.5, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .lineLimit(3)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    @ViewBuilder
    private func bannerActionButtons(stretchEqual: Bool) -> some View {
        HStack(spacing: 10) {
            Button(action: onSwitchRoute) {
                Text("切换线路")
                    .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.18)
                    .lineLimit(1)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .padding(.horizontal, 12)
                    .frame(maxWidth: stretchEqual ? .infinity : nil)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgSurface, in: Capsule())
                    .contentShape(Capsule())
            }
            .obsidianGlassButton()
            .fixedSize(horizontal: !stretchEqual, vertical: false)

            if let onReauthenticate, isAuthExpired {
                Button(action: onReauthenticate) {
                    Text("重新验证账号")
                        .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.18)
                        .lineLimit(1)
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .padding(.horizontal, 14)
                        .frame(maxWidth: stretchEqual ? .infinity : nil)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.ctaFill, in: Capsule())
                        .contentShape(Capsule())
                }
                .obsidianPrimaryCTAButton()
                .fixedSize(horizontal: !stretchEqual, vertical: false)
            } else {
                Button(action: onRetry) {
                    HStack(spacing: 5) {
                        if isLoading {
                            ProgressView().controlSize(.small)
                        }
                        Text("重试")
                            .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.18)
                            .lineLimit(1)
                    }
                    .foregroundStyle(ObsidianPalette.ctaText)
                    .padding(.horizontal, 14)
                    .frame(maxWidth: stretchEqual ? .infinity : nil)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.ctaFill, in: Capsule())
                    .contentShape(Capsule())
                }
                .obsidianPrimaryCTAButton()
                .fixedSize(horizontal: !stretchEqual, vertical: false)
            }
        }
    }
}

// MARK: - Responsive Poster Grid Library View (Filter Chips + Category Switcher + Sort)

public struct CinemaLibraryView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    public let title: String
    public let kindFilter: CinemaMediaKind?
    public let forceFavoritesOnly: Bool
    public let isCompactMobile: Bool
    public let topSafeClearance: CGFloat
    public let leadingTitleOffset: CGFloat
    public let trailingTitleOffset: CGFloat
    public let showsInlineCategoryMenu: Bool

    public init(
        coordinator: FramaAppCoordinator,
        title: String,
        kindFilter: CinemaMediaKind? = nil,
        forceFavoritesOnly: Bool = false,
        isCompactMobile: Bool = false,
        topSafeClearance: CGFloat = 0,
        leadingTitleOffset: CGFloat = 0,
        trailingTitleOffset: CGFloat = 0,
        showsInlineCategoryMenu: Bool = false
    ) {
        self.coordinator = coordinator
        self.title = title
        self.kindFilter = kindFilter
        self.forceFavoritesOnly = forceFavoritesOnly
        self.isCompactMobile = isCompactMobile
        self.topSafeClearance = topSafeClearance
        self.leadingTitleOffset = leadingTitleOffset
        self.trailingTitleOffset = trailingTitleOffset
        self.showsInlineCategoryMenu = showsInlineCategoryMenu
    }

    private var displayedItems: [CinemaCatalogItem] {
        coordinator.filteredLibraryItems(kindFilter: kindFilter, forceFavoritesOnly: forceFavoritesOnly)
    }

    private var candidateServerViews: [MediaLibraryView] {
        guard !forceFavoritesOnly else { return [] }
        return coordinator.availableLibraryViews(for: kindFilter)
    }

    public var body: some View {
        #if os(macOS)
        let showLibraryIndicators = true
        #else
        let showLibraryIndicators = false
        #endif
        return ScrollView(.vertical, showsIndicators: showLibraryIndicators) {
            VStack(alignment: .leading, spacing: isCompactMobile ? 12 : 18) {
                // Two-tier Header: Full-width single-line subtitle prevents `体 / 验库` awkward wrap on iPhone (`[A-08]`)!
                let effectiveTitle = coordinator.selectedPersonFilter.map { "\($0.name) · 作品集" } ?? title
                let usesClientSideFilter = (coordinator.libraryFilter == .hdr4K || coordinator.libraryFilter == .downloaded)
                let totalCount = (!forceFavoritesOnly && coordinator.selectedPersonFilter == nil && !usesClientSideFilter
                    ? coordinator.activeLibraryServerTotalCount
                    : nil) ?? displayedItems.count

                VStack(alignment: .leading, spacing: 6) {
                    // Responsive header (`[A9-P2-08]`): single row when space allows; wraps filter/sort controls cleanly
                    // beneath long cast filmography titles or Accessibility Dynamic Type without crushing title width!
                    ViewThatFits(in: .horizontal) {
                        HStack(alignment: .center, spacing: 10) {
                            libraryHeaderTitleControl(effectiveTitle: effectiveTitle)
                                .padding(.leading, leadingTitleOffset)
                            Spacer(minLength: 8)
                            libraryHeaderFilterAndSortControls
                                .padding(.trailing, trailingTitleOffset)
                        }
                        VStack(alignment: .leading, spacing: 8) {
                            libraryHeaderTitleControl(effectiveTitle: effectiveTitle)
                                .padding(.leading, leadingTitleOffset)
                            HStack(spacing: 10) {
                                Spacer(minLength: 0)
                                libraryHeaderFilterAndSortControls
                                    .padding(.trailing, trailingTitleOffset)
                            }
                        }
                    }

                    HStack(spacing: 8) {
                        let scopeSuffix = (usesClientSideFilter && coordinator.canLoadMoreLibraryPage) ? "（已加载项内筛选）" : ""
                        #if os(macOS)
                        let subtitleText = coordinator.isMacSidebarExpanded
                            ? "共 \(totalCount) 部\(scopeSuffix)"
                            : "共 \(totalCount) 部\(scopeSuffix) · \(coordinator.activeServer?.name ?? "本地媒体库")"
                        #else
                        let subtitleText = "共 \(totalCount) 部\(scopeSuffix) · \(coordinator.activeServer?.name ?? "本地媒体库")"
                        #endif
                        Text(subtitleText)
                            .obsidianFont(size: 12.5, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textMuted)
                            .monospacedDigit()
                            .lineLimit(1)
                            .truncationMode(.tail)
                        Spacer(minLength: 4)
                        if isCompactMobile && candidateServerViews.count > 1 {
                            let currentViewName = candidateServerViews.first(where: {
                                $0.id == (coordinator.selectedLibraryViewID(for: coordinator.selectedSection) ?? candidateServerViews.first?.id)
                            })?.name ?? "全部子库"
                            Menu {
                                ForEach(candidateServerViews, id: \.id) { view in
                                    let isSelected = (coordinator.selectedLibraryViewID(for: coordinator.selectedSection) ?? candidateServerViews.first?.id) == view.id
                                    Button {
                                        coordinator.setSelectedLibraryViewID(view.id, for: coordinator.selectedSection)
                                    } label: {
                                        HStack {
                                            Text(view.name)
                                            if isSelected { Image(systemName: "checkmark") }
                                        }
                                    }
                                }
                            } label: {
                                HStack(spacing: 5) {
                                    Image(systemName: "folder")
                                        .font(.system(size: 11.5, weight: .semibold))
                                    Text(currentViewName)
                                        .obsidianFont(size: 12, weight: .medium, maxScale: 1.15)
                                        .lineLimit(1)
                                }
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 10)
                                .frame(minHeight: 32)
                                .background(ObsidianPalette.bgElevated, in: Capsule())
                                .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                                .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                        }
                    }
                    // Pixel-exact 0pt left alignment with header title when iPad sidebar is collapsed (`[A9-P2-03]`)!
                    .padding(.leading, leadingTitleOffset)
                }

                // Compact Mobile Media Category Switcher: hidden when top inline category menu (`电影 ⌄`) already handles 1-tap switching (`[A8-P2-03]`)!
                if isCompactMobile && !showsInlineCategoryMenu && coordinator.selectedPersonFilter == nil {
                    HStack(spacing: 8) {
                        mobileCategoryPill(title: "电影", section: .movies, active: coordinator.selectedSection == .movies)
                        mobileCategoryPill(title: "剧集", section: .series, active: coordinator.selectedSection == .series)
                        mobileCategoryPill(title: "收藏", section: .favorites, active: coordinator.selectedSection == .favorites)
                    }
                }

                // Multi-Library Server View Switcher on Desktop / iPad (Luminous Glass Active Pill — Zero Multi-Row White Blocks!)
                if !isCompactMobile && candidateServerViews.count > 1 {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(candidateServerViews, id: \.id) { view in
                                let isSelected = (coordinator.selectedLibraryViewID(for: coordinator.selectedSection) ?? candidateServerViews.first?.id) == view.id
                                Button {
                                    coordinator.setSelectedLibraryViewID(view.id, for: coordinator.selectedSection)
                                } label: {
                                    HStack(spacing: 6) {
                                        Image(systemName: "folder.fill")
                                            .font(.system(size: 11.5))
                                        Text(view.name)
                                            .font(.system(size: 13, weight: isSelected ? .bold : .medium))
                                    }
                                    .foregroundStyle(isSelected ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(isSelected ? Color.white.opacity(0.16) : ObsidianPalette.bgElevated, in: Capsule())
                                    .overlay(
                                        Capsule().strokeBorder(
                                            isSelected ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline,
                                            lineWidth: isSelected ? 0.95 : 0.7
                                        )
                                    )
                                }
                                .obsidianGlassButton()
                                .accessibilityAddTraits(isSelected ? [.isButton, .isSelected] : [.isButton])
                            }
                        }
                    }
                }

                if let err = coordinator.statusErrorMessage, !err.isEmpty {
                    let isAuthExpired = (coordinator.requiresReauthenticationServerID != nil)
                    ServerStatusErrorBanner(
                        message: err,
                        isLoading: coordinator.isLoadingCatalog,
                        isAuthExpired: isAuthExpired,
                        onRetry: { Task { await coordinator.reloadLiveServersAndHome() } },
                        onSwitchRoute: { coordinator.openRouteManagement() },
                        onReauthenticate: isAuthExpired ? {
                            coordinator.openReauthenticationSheet()
                        } : nil
                    )
                }

                // Active Cast Filter Pill (if navigated from Cast chip)
                if let person = coordinator.selectedPersonFilter {
                    HStack(spacing: 8) {
                        Image(systemName: "person.fill")
                            .font(.system(size: 12))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Text("演职员：\(person.name)")
                            .font(.system(size: 13, weight: .medium))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Button {
                            coordinator.clearCastFilter()
                        } label: {
                            HStack(spacing: 3) {
                                Text("清除筛选")
                                Image(systemName: "xmark.circle.fill")
                            }
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .higTouchTarget(minWidth: 68, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                    .padding(.horizontal, 14)
                    .background(ObsidianPalette.bgCard, in: Capsule())
                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                }

                // Quick Filter Chips (Edge-to-Edge horizontal scroll with ZERO harsh right fade; preserves "已收藏" on iPhone `[UX-01, UX-08]`)
                if !forceFavoritesOnly {
                    let visibleChips = LibraryQuickFilter.allCases
                    let hInset: CGFloat = isCompactMobile ? 16 : 28
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: isCompactMobile ? 8 : 9) {
                            ForEach(visibleChips) { chip in
                                let active = coordinator.libraryFilter == chip
                                Button {
                                    coordinator.libraryFilter = chip
                                } label: {
                                    Text(chip.rawValue)
                                        .obsidianFont(size: 13, weight: active ? .bold : .medium, maxScale: 1.18)
                                        .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                        .padding(.horizontal, isCompactMobile ? 14 : 16)
                                        .frame(height: isCompactMobile ? 34 : 36)
                                        .background(
                                            active ? Color.white.opacity(0.16) : ObsidianPalette.bgElevated,
                                            in: Capsule(style: .circular)
                                        )
                                        .overlay(
                                            Capsule(style: .circular)
                                                .strokeBorder(
                                                    active ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline,
                                                    lineWidth: active ? 0.95 : 0.7
                                                )
                                        )
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .contentShape(Rectangle())
                                }
                                .obsidianGlassButton()
                                .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
                            }
                        }
                        .padding(.horizontal, hInset)
                    }
                    .padding(.horizontal, -hInset)

                    // Surface an actionable scan-more capsule when client-side filters (`4K HDR` / `已缓存`) run over
                    // partially paginated live libraries so users never think matching titles are missing (`[R11-A-P2-04]`)!
                    if usesClientSideFilter && coordinator.canLoadMoreLibraryPage && !displayedItems.isEmpty {
                        Button {
                            Task {
                                await coordinator.loadNextLibraryPageIfNeeded(
                                    for: coordinator.selectedSection,
                                    reset: false
                                )
                            }
                        } label: {
                            HStack(spacing: 6) {
                                Image(systemName: "magnifyingglass.circle")
                                    .font(.system(size: 12.5, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.accentGold)
                                Text(coordinator.isLoadingMoreLibraryPage ? "正在检索更多片库条目…" : "已检索当前已加载影片 · 点击加载更多以扩大筛选")
                                    .obsidianFont(size: 12, weight: .medium, maxScale: 1.15)
                                    .foregroundStyle(ObsidianPalette.textSecondary)
                                    .lineLimit(1)
                            }
                            .padding(.horizontal, 12)
                            .frame(minHeight: 34)
                            .background(ObsidianPalette.bgElevated, in: Capsule())
                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.75))
                            .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                        .disabled(coordinator.isLoadingMoreLibraryPage)
                    }
                }

                if displayedItems.isEmpty && (coordinator.isLoadingCatalog || coordinator.isLoadingMoreLibraryPage || coordinator.isLoadingPersonFilmography) {
                    ObsidianPosterGridSkeletonView(isCompactMobile: isCompactMobile)
                } else if displayedItems.isEmpty {
                    VStack(spacing: 14) {
                        Image(systemName: forceFavoritesOnly ? "heart" : "film.stack")
                            .font(.system(size: 34, weight: .light))
                            .foregroundStyle(ObsidianPalette.textMuted)
                        Text(forceFavoritesOnly ? "还没有收藏任何影片" : "没有符合当前筛选条件的影片")
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Text(forceFavoritesOnly ? "在影片海报或详情页点击爱心按钮，即可把喜爱的电影与剧集收入此处。" : "可以重置筛选条件查看全部内容，或切换其他媒体服务器。")
                            .font(.system(size: 13.5))
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .multilineTextAlignment(.center)
                            .frame(maxWidth: 420)

                        HStack(spacing: 12) {
                            if !forceFavoritesOnly && coordinator.canLoadMoreLibraryPage && !coordinator.isLoadingMoreLibraryPage {
                                Button {
                                    Task {
                                        await coordinator.loadNextLibraryPageIfNeeded(
                                            for: coordinator.selectedSection,
                                            reset: false
                                        )
                                    }
                                } label: {
                                    Text("继续检索下一页片库")
                                        .obsidianFont(size: 13.5, weight: .bold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.ctaText)
                                        .padding(.horizontal, 18)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(ObsidianPalette.ctaFill, in: Capsule())
                                }
                                .obsidianPrimaryCTAButton()
                            }
                            if coordinator.libraryFilter != .all || coordinator.selectedPersonFilter != nil || coordinator.libraryGenreFilter != nil || coordinator.libraryDecadeFilter != .all {
                                Button {
                                    coordinator.libraryFilter = .all
                                    coordinator.libraryGenreFilter = nil
                                    coordinator.libraryDecadeFilter = .all
                                    coordinator.clearCastFilter()
                                } label: {
                                    Text("重置筛选条件")
                                        .obsidianFont(size: 13.5, weight: .bold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .padding(.horizontal, 18)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(ObsidianPalette.bgSurface, in: Capsule())
                                }
                                .obsidianGlassButton()
                            }
                            if !coordinator.isKidsModeActive {
                                Button {
                                    coordinator.isPresentingAddServer = true
                                } label: {
                                    Text("添加媒体服务器")
                                        .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .padding(.horizontal, 18)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(ObsidianPalette.bgSurface, in: Capsule())
                                }
                                .obsidianGlassButton()
                            }
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 64)
                } else {
                    let minColWidth: CGFloat = isCompactMobile
                        ? 106
                        : CGFloat(156.0 * coordinator.posterColumnDensity)
                    let columns = [GridItem(.adaptive(minimum: minColWidth, maximum: minColWidth + 56), spacing: isCompactMobile ? 14 : 20, alignment: .top)]
                    let itemsSnapshot = displayedItems
                    let paginationThresholdIdx = max(0, itemsSnapshot.count - 4)

                    LazyVGrid(columns: columns, alignment: .leading, spacing: isCompactMobile ? 18 : 26) {
                        ForEach(Array(itemsSnapshot.enumerated()), id: \.element.id) { index, item in
                            CinemaPosterCard(
                                item: item,
                                authContext: coordinator.activeAuthContext,
                                isDownloaded: coordinator.offlineManager.isDownloaded(
                                    serverId: item.serverId,
                                    itemId: item.id,
                                    profileId: coordinator.activeProfileID,
                                    isKidsMode: coordinator.isKidsModeActive
                                ),
                                compactMobileTitle: isCompactMobile,
                                onOpenDetail: { coordinator.openDetail(for: item) },
                                onQuickPlay: { Task { await coordinator.startPlayback(item: item) } },
                                onToggleFavorite: { coordinator.toggleFavorite(itemID: item.id) },
                                onToggleWatched: { coordinator.toggleWatched(itemID: item.id) },
                                onDownload: { coordinator.downloadToOfflineCache(item: item) }
                            )
                            .onAppear {
                                if index >= paginationThresholdIdx {
                                    Task {
                                        await coordinator.loadNextLibraryPageIfNeeded(
                                            for: forceFavoritesOnly ? .favorites : coordinator.selectedSection,
                                            reset: false
                                        )
                                    }
                                }
                            }
                        }
                    }

                    let canLoadMoreAny = forceFavoritesOnly ? coordinator.canLoadMoreFavoritesPage : coordinator.canLoadMoreLibraryPage
                    if coordinator.isLoadingMoreLibraryPage {
                        HStack(spacing: 8) {
                            ProgressView().controlSize(.small)
                            Text("正在加载更多片库内容…")
                                .font(.system(size: 12.5))
                                .foregroundStyle(ObsidianPalette.textMuted)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.top, 8)
                    } else if canLoadMoreAny {
                        HStack {
                            Spacer()
                            Button {
                                Task {
                                    await coordinator.loadNextLibraryPageIfNeeded(
                                        for: forceFavoritesOnly ? .favorites : coordinator.selectedSection,
                                        reset: false
                                    )
                                }
                            } label: {
                                Text(forceFavoritesOnly ? "加载更多收藏影片" : "加载更多片库内容")
                                    .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textSecondary)
                                    .padding(.horizontal, 18)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.bgElevated, in: Capsule())
                                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                            }
                            .obsidianGlassButton()
                            Spacer()
                        }
                        .padding(.top, 8)
                    }
                }

                Spacer(minLength: isCompactMobile ? 128 : 48)
            }
            .padding(.horizontal, isCompactMobile ? 16 : 28)
            .padding(.top, max(isCompactMobile ? 10 : 18, topSafeClearance))
        }
        .refreshable {
            await coordinator.loadNextLibraryPageIfNeeded(
                for: forceFavoritesOnly ? .favorites : coordinator.selectedSection,
                reset: true
            )
        }
        .background(ObsidianPalette.bgDeep)
        .task(id: "\(coordinator.activeServerID)-\(coordinator.selectedSection.rawValue)-\(coordinator.activeProfileID)-\(forceFavoritesOnly)") {
            // Do not overwrite an active Cast Filmography filter on mount (`[A12-P1-02]`)!
            if coordinator.selectedPersonFilter != nil && !forceFavoritesOnly {
                return
            }
            await coordinator.loadNextLibraryPageIfNeeded(
                for: forceFavoritesOnly ? .favorites : coordinator.selectedSection,
                reset: true
            )
        }
    }

    @ViewBuilder
    private func libraryHeaderTitleControl(effectiveTitle: String) -> some View {
        if showsInlineCategoryMenu && coordinator.selectedPersonFilter == nil {
            Menu {
                ForEach([FramaNavigationSection.movies, .series, .favorites]) { sec in
                    Button {
                        coordinator.selectedSection = sec
                    } label: {
                        HStack {
                            Text(sec.title)
                            if coordinator.selectedSection == sec {
                                Image(systemName: "checkmark")
                            }
                        }
                    }
                }
            } label: {
                HStack(spacing: 6) {
                    Text(effectiveTitle)
                        .obsidianFont(size: 26, weight: .bold, relativeTo: .largeTitle, maxScale: 1.25)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .lineLimit(1)
                    Image(systemName: "chevron.down")
                        .font(.system(size: 13, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textSecondary)
                }
                .frame(minHeight: ObsidianMetrics.minTouchTarget, alignment: .leading)
            }
            .obsidianGlassButton(cornerRadius: 8)
            .fixedSize(horizontal: true, vertical: false)
            .accessibilityLabel("\(effectiveTitle)，轻点切换片库分类")
        } else {
            Text(effectiveTitle)
                .obsidianFont(size: isCompactMobile ? 28 : 26, weight: .bold, relativeTo: .largeTitle, maxScale: 1.25)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .lineLimit(1)
                #if os(macOS)
                .frame(alignment: .leading)
                #else
                .frame(minHeight: ObsidianMetrics.minTouchTarget, alignment: .leading)
                #endif
        }
    }

    private var libraryHeaderFilterAndSortControls: some View {
        HStack(spacing: 8) {
            if !forceFavoritesOnly {
                let hasAdvancedFilter = (coordinator.libraryGenreFilter != nil || coordinator.libraryDecadeFilter != .all)
                Menu {
                    Section("题材类型") {
                        Button {
                            coordinator.libraryGenreFilter = nil
                        } label: {
                            HStack {
                                Text("全部题材")
                                if coordinator.libraryGenreFilter == nil { Image(systemName: "checkmark") }
                            }
                        }
                        ForEach(coordinator.dynamicLibraryGenres(for: coordinator.selectedSection, forceFavoritesOnly: forceFavoritesOnly), id: \.self) { g in
                            Button {
                                coordinator.libraryGenreFilter = g
                            } label: {
                                HStack {
                                    Text(g)
                                    if coordinator.libraryGenreFilter == g { Image(systemName: "checkmark") }
                                }
                            }
                        }
                    }
                    Section("发行年代") {
                        ForEach(LibraryYearDecadeFilter.allCases) { dec in
                            Button {
                                coordinator.libraryDecadeFilter = dec
                            } label: {
                                HStack {
                                    Text(dec.rawValue)
                                    if coordinator.libraryDecadeFilter == dec { Image(systemName: "checkmark") }
                                }
                            }
                        }
                    }
                    if hasAdvancedFilter {
                        Divider()
                        Button("清除题材与年代筛选", role: .destructive) {
                            coordinator.libraryGenreFilter = nil
                            coordinator.libraryDecadeFilter = .all
                        }
                    }
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: hasAdvancedFilter ? "line.3.horizontal.decrease.circle.fill" : "line.3.horizontal.decrease.circle")
                            .font(.system(size: 12, weight: .semibold))
                        Text(coordinator.libraryGenreFilter ?? (coordinator.libraryDecadeFilter == .all ? "题材/年代" : coordinator.libraryDecadeFilter.rawValue))
                            .obsidianFont(size: 13, weight: .medium, maxScale: 1.2)
                            .lineLimit(1)
                    }
                    .foregroundStyle(hasAdvancedFilter ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                    .padding(.horizontal, 12)
                    #if os(macOS)
                    .frame(minHeight: 36)
                    #else
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    #endif
                    .background(ObsidianPalette.bgElevated, in: Capsule(style: .circular))
                    .overlay(Capsule(style: .circular).strokeBorder(hasAdvancedFilter ? ObsidianPalette.accentGold.opacity(0.45) : ObsidianPalette.borderHairline, lineWidth: 0.8))
                    .contentShape(Capsule())
                    .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                }
                #if os(macOS)
                .menuStyle(.button)
                .menuIndicator(.hidden)
                #endif
                .obsidianGlassButton()
                .fixedSize(horizontal: true, vertical: false)
            }

            Menu {
                ForEach(LibrarySortOption.allCases) { opt in
                    Button {
                        coordinator.librarySort = opt
                    } label: {
                        HStack {
                            Text(opt.rawValue)
                            if coordinator.librarySort == opt {
                                Image(systemName: "checkmark")
                            }
                        }
                    }
                }
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: "arrow.up.arrow.down")
                        .font(.system(size: 12, weight: .semibold))
                    Text(coordinator.librarySort.rawValue)
                        .obsidianFont(size: 13, weight: .medium, maxScale: 1.2)
                        .lineLimit(1)
                }
                .foregroundStyle(ObsidianPalette.textPrimary)
                .padding(.horizontal, 14)
                #if os(macOS)
                .frame(minHeight: 36)
                #else
                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                #endif
                .background(ObsidianPalette.bgElevated, in: Capsule(style: .circular))
                .overlay(Capsule(style: .circular).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                .contentShape(Capsule(style: .circular))
                .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
            }
            #if os(macOS)
            .menuStyle(.button)
            .menuIndicator(.hidden)
            #endif
            .obsidianGlassButton()
            .fixedSize(horizontal: true, vertical: false)
        }
    }

    private func mobileCategoryPill(title: String, section: FramaNavigationSection, active: Bool) -> some View {
        Button {
            coordinator.selectedSection = section
        } label: {
            Text(title)
                .obsidianFont(size: 13, weight: active ? .bold : .medium, maxScale: 1.18)
                .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                .frame(maxWidth: .infinity)
                .frame(minHeight: 36)
                .background(
                    active ? Color.white.opacity(0.14) : ObsidianPalette.bgElevated,
                    in: RoundedRectangle(cornerRadius: 11, style: .continuous)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 11, style: .continuous)
                        .strokeBorder(active ? ObsidianPalette.borderGlassHighlight : ObsidianPalette.borderHairline, lineWidth: 0.8)
                )
                .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
        }
        .obsidianGlassButton(cornerRadius: 11)
        .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
    }
}

// MARK: - Profile-Isolated Offline Cache & 5G Cellular Protection View

public struct CinemaDownloadsView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    @ObservedObject private var offlineManager: OfflineDownloadManager
    public let isCompactMobile: Bool
    public let topSafeClearance: CGFloat
    public let leadingTitleOffset: CGFloat
    @State private var expandedSeriesKeys: Set<String> = []
    @State private var confirmClearAllOffline = false
    @State private var pendingCellularResumeEntry: OfflineDownloadEntry?

    public init(
        coordinator: FramaAppCoordinator,
        isCompactMobile: Bool = false,
        topSafeClearance: CGFloat = 0,
        leadingTitleOffset: CGFloat = 0
    ) {
        self.coordinator = coordinator
        self.offlineManager = coordinator.offlineManager
        self.isCompactMobile = isCompactMobile
        self.topSafeClearance = topSafeClearance
        self.leadingTitleOffset = leadingTitleOffset
    }

    private var formattedTotalUsed: String {
        let bytes = offlineManager.totalDiskBytes(
            for: coordinator.activeProfileID,
            isKidsMode: coordinator.isKidsModeActive
        )
        let mb = Double(bytes) / (1024.0 * 1024.0)
        if mb >= 1024.0 {
            return String(format: "%.2f GB", mb / 1024.0)
        }
        if mb >= 0.1 {
            return String(format: "%.1f MB", mb)
        }
        return "0 MB"
    }

    private var formattedDeviceAvailableSpace: String? {
        let homeURL = URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
        if let values = try? homeURL.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]),
           let avail = values.volumeAvailableCapacityForImportantUsage,
           avail > 0
        {
            return ByteCountFormatter.string(fromByteCount: avail, countStyle: .file)
        }
        return nil
    }

    public var body: some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: 20) {
                HStack(alignment: .top, spacing: 12) {
                    if isCompactMobile {
                        Button {
                            coordinator.selectedSection = coordinator.previousSectionBeforeDownloads
                        } label: {
                            Image(systemName: "chevron.left")
                                .font(.system(size: 14, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .frame(width: 36, height: 36)
                                .background(ObsidianPalette.bgElevated, in: Circle())
                                .overlay(Circle().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                                .higTouchTarget()
                        }
                        .obsidianGlassButton()
                        .accessibilityLabel("返回上一页")
                    }

                    VStack(alignment: .leading, spacing: 2) {
                        Text("离线缓存")
                            .obsidianFont(size: isCompactMobile ? 30 : 26, weight: .bold, relativeTo: .largeTitle, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget, alignment: .leading)
                        let freeSuffix = formattedDeviceAvailableSpace.map { " · 本机可用 \($0)" } ?? ""
                        Text("\(coordinator.isKidsModeActive ? "儿童空间独立目录" : "个人空间独立目录") · 已用 \(formattedTotalUsed)\(freeSuffix)")
                            .obsidianFont(size: 12.5, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textMuted)
                            .monospacedDigit()
                            .lineLimit(2)
                    }
                    .padding(.leading, leadingTitleOffset)
                    Spacer()
                    if !coordinator.visibleDownloads.isEmpty && !coordinator.isKidsModeActive {
                        Button {
                            confirmClearAllOffline = true
                        } label: {
                            Text("清空全部")
                                .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.dangerRose)
                                .padding(.horizontal, 14)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.dangerRose.opacity(0.12), in: Capsule())
                        }
                        .obsidianGlassButton()
                        .alert("确认清空全部离线缓存？", isPresented: $confirmClearAllOffline) {
                            Button("清空 \(coordinator.visibleDownloads.count) 部（\(formattedTotalUsed)）", role: .destructive) {
                                offlineManager.clearProfileCache(profileId: coordinator.activeProfileID)
                                coordinator.presentToast("已清空当前空间的离线缓存")
                            }
                            Button("取消", role: .cancel) {}
                        } message: {
                            Text("将从本机删除当前空间下已缓存的 \(coordinator.visibleDownloads.count) 部影片（共占用 \(formattedTotalUsed)），此操作不可恢复。")
                        }
                    }
                }

                #if os(macOS)
                let showCellularPolicyCard = offlineManager.isOnCellular
                #else
                let showCellularPolicyCard = true
                #endif

                // 5G Cellular Streaming Quality & Wi-Fi Download Guard Card (Shown on iOS/iPadOS, or macOS only when tethered to Personal Hotspot!)
                if coordinator.isKidsModeActive && showCellularPolicyCard {
                    HStack(spacing: 12) {
                        Image(systemName: "lock.shield.fill")
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.watchedMint)
                        VStack(alignment: .leading, spacing: 3) {
                            Text("网络流量保护与缓存清理已由家长锁定")
                                .font(.system(size: 13.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Text("当前策略：\(offlineManager.wifiOnlyDownloads ? "仅 Wi-Fi 下载" : "允许蜂窝下载") · 移动网络 \(offlineManager.cellularPolicy.shortLabel)。如需更改或删除离线动画，请先验证家长身份。")
                                .font(.system(size: 12))
                                .foregroundStyle(ObsidianPalette.textSecondary)
                        }
                        Spacer()
                    }
                    .padding(16)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                } else if showCellularPolicyCard {
                    VStack(alignment: .leading, spacing: 14) {
                        Toggle(isOn: $offlineManager.wifiOnlyDownloads) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("仅在 Wi-Fi 或有线网络下自动缓存")
                                    .font(.system(size: 14, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                Text("切换到移动蜂窝或热点网络时自动暂停后台下载，节省移动流量。")
                                    .font(.system(size: 12))
                                    .foregroundStyle(ObsidianPalette.textMuted)
                            }
                        }
                        .toggleStyle(ObsidianSwitchToggleStyle())

                        Divider().overlay(ObsidianPalette.borderHairline)

                        VStack(alignment: .leading, spacing: 8) {
                            HStack {
                                Text("蜂窝网络在线播放画质策略")
                                    .font(.system(size: 13.5, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                Spacer()
                                Text(offlineManager.isOnCellular ? "当前：移动蜂窝 / 热点" : "当前：Wi-Fi / 局域网")
                                    .font(.system(size: 11.5, weight: .medium))
                                    .foregroundStyle(offlineManager.isOnCellular ? ObsidianPalette.accentGold : ObsidianPalette.watchedMint)
                            }

                            HStack(spacing: 8) {
                                ForEach(CellularStreamingPolicy.allCases) { policy in
                                    let selected = offlineManager.cellularPolicy == policy
                                    Button {
                                        offlineManager.cellularPolicy = policy
                                    } label: {
                                        Text(policy.shortLabel)
                                            .obsidianFont(size: 12.5, weight: selected ? .bold : .medium, maxScale: 1.2)
                                            .foregroundStyle(selected ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                            .padding(.horizontal, 14)
                                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                            .background(selected ? Color.white.opacity(0.16) : ObsidianPalette.bgSurface, in: Capsule())
                                            .overlay(
                                                Capsule().strokeBorder(
                                                    selected ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline,
                                                    lineWidth: selected ? 0.95 : 0.7
                                                )
                                            )
                                    }
                                    .obsidianGlassButton()
                                    .accessibilityAddTraits(selected ? [.isButton, .isSelected] : [.isButton])
                                }
                            }
                        }
                    }
                    .padding(18)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                }

                let entries = coordinator.visibleDownloads
                let hasInFlightDownloads = entries.contains { $0.state == .downloading || $0.state == .queued }
                if hasInFlightDownloads {
                    HStack(spacing: 8) {
                        Image(systemName: "info.circle")
                            .font(.system(size: 13))
                            .foregroundStyle(ObsidianPalette.watchedMint)
                        Text("为保证下载稳定，缓存大文件时建议保持应用在前台；切出后台后将自动保存进度并在返回时断点续传。")
                            .obsidianFont(size: 12, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                    }
                    .padding(12)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                }
                if entries.isEmpty {
                    VStack(spacing: 12) {
                        Image(systemName: "arrow.down.circle")
                            .font(.system(size: 34, weight: .light))
                            .foregroundStyle(ObsidianPalette.textMuted)
                        Text("暂无离线影片")
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Text("在高铁或航班出行前，可在任意影片详情页点击下载图标，将影片缓存至本机无网观看。")
                            .font(.system(size: 13.5))
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .multilineTextAlignment(.center)
                            .frame(maxWidth: 420)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 48)
                } else {
                    groupedDownloadsListView(entries: entries)
                }

                Spacer(minLength: isCompactMobile ? 108 : 40)
            }
            .padding(.horizontal, isCompactMobile ? 16 : 28)
            .padding(.top, max(isCompactMobile ? 10 : 18, topSafeClearance))
        }
        .background(ObsidianPalette.bgDeep)
        .alert(
            "使用蜂窝流量继续下载？",
            isPresented: Binding(
                get: { pendingCellularResumeEntry != nil },
                set: { if !$0 { pendingCellularResumeEntry = nil } }
            )
        ) {
            Button("使用流量继续") {
                if let target = pendingCellularResumeEntry {
                    pendingCellularResumeEntry = nil
                    coordinator.retryOfflineDownload(target, bypassWifiOnlyGuard: true)
                }
            }
            Button("等待 Wi-Fi", role: .cancel) {
                pendingCellularResumeEntry = nil
            }
        } message: {
            Text("当前处于移动蜂窝网络，确认后将为「\(pendingCellularResumeEntry?.title ?? "该影片")」单次允许使用蜂窝流量完成离线缓存。")
        }
        .cinemaInteractiveEdgePop(isEnabled: isCompactMobile) {
            coordinator.selectedSection = coordinator.previousSectionBeforeDownloads
        }
    }

    private enum OfflineDisplayItem: Identifiable {
        case single(OfflineDownloadEntry)
        case seriesGroup(key: String, representative: OfflineDownloadEntry, episodes: [OfflineDownloadEntry])

        var id: String {
            switch self {
            case .single(let e): return "single:\(e.id)"
            case .seriesGroup(let k, _, _): return "group:\(k)"
            }
        }
    }

    private func computeOfflineDisplayItems(from entries: [OfflineDownloadEntry]) -> [OfflineDisplayItem] {
        let seriesBuckets = Dictionary(grouping: entries.filter { $0.mediaKind == .series && $0.episodeId != nil }) {
            "\($0.serverId)::\($0.itemId)"
        }
        let multiEpisodeKeys = Set(seriesBuckets.filter { $0.value.count >= 2 }.keys)
        var emittedKeys: Set<String> = []
        var items: [OfflineDisplayItem] = []
        for entry in entries {
            let seriesKey = "\(entry.serverId)::\(entry.itemId)"
            if multiEpisodeKeys.contains(seriesKey), let groupList = seriesBuckets[seriesKey] {
                if emittedKeys.insert(seriesKey).inserted {
                    let sortedEps = groupList.sorted { lhs, rhs in
                        let lc = FramaAppCoordinator.parseSeasonAndEpisodeCode(lhs.episodeCodeLabel)
                        let rc = FramaAppCoordinator.parseSeasonAndEpisodeCode(rhs.episodeCodeLabel)
                        if lc.season != rc.season { return lc.season < rc.season }
                        return lc.episode < rc.episode
                    }
                    items.append(.seriesGroup(key: seriesKey, representative: entry, episodes: sortedEps))
                }
            } else {
                items.append(.single(entry))
            }
        }
        return items
    }

    @ViewBuilder
    private func groupedDownloadsListView(entries: [OfflineDownloadEntry]) -> some View {
        let displayItems = computeOfflineDisplayItems(from: entries)

        LazyVStack(spacing: 12) {
            ForEach(displayItems) { displayItem in
                switch displayItem {
                case .seriesGroup(let seriesKey, let entry, let groupList):
                    let isExpanded = expandedSeriesKeys.contains(seriesKey)
                    let completedCount = groupList.filter { $0.state == .completed }.count
                    let activeCount = groupList.filter { $0.state == .downloading || $0.state == .queued || $0.state == .pausedCellularGuard }.count
                    let failedCount = groupList.filter { $0.state == .failed }.count
                    let totalBytes = groupList.reduce(Int64(0)) { $0 + max($1.downloadedBytes, $1.totalBytes) }
                    let totalText = ByteCountFormatter.string(fromByteCount: max(0, totalBytes), countStyle: .file)
                    let statusSummary: String = {
                        var parts: [String] = []
                        if completedCount > 0 { parts.append("已缓存 \(completedCount) 集") }
                        if activeCount > 0 { parts.append("\(activeCount) 集缓存中") }
                        if failedCount > 0 { parts.append("\(failedCount) 集异常") }
                        if parts.isEmpty { parts.append("共 \(groupList.count) 集") }
                        parts.append("共占用 \(totalText)")
                        return parts.joined(separator: " · ")
                    }()
                    VStack(spacing: 8) {
                        Button {
                            if isExpanded {
                                expandedSeriesKeys.remove(seriesKey)
                            } else {
                                expandedSeriesKeys.insert(seriesKey)
                            }
                        } label: {
                            HStack(spacing: 14) {
                                FramaArtworkView(
                                    artworkSource: entry.posterArtwork,
                                    role: .poster,
                                        authContext: coordinator.activeAuthContext,
                                        expectedServerID: entry.serverId,
                                        fallbackTitle: entry.title
                                    )
                                    .frame(width: 52, height: 78)
                                    .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))

                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(entry.title)
                                            .obsidianFont(size: 15, weight: .bold, maxScale: 1.25)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                            .lineLimit(1)
                                        Text(statusSummary)
                                            .obsidianFont(size: 12.5, weight: .medium, maxScale: 1.2)
                                            .foregroundStyle(failedCount > 0 ? ObsidianPalette.accentGold : ObsidianPalette.watchedMint)
                                            .monospacedDigit()
                                    }
                                    Spacer()
                                    Label(isExpanded ? "收起分集" : "展开 \(groupList.count) 集", systemImage: isExpanded ? "chevron.up" : "chevron.down")
                                        .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textSecondary)
                                        .padding(.horizontal, 12)
                                        .frame(minHeight: 36)
                                        .background(Color.white.opacity(0.08), in: Capsule())
                                }
                                .padding(12)
                                .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                            }
                            .obsidianRowButton()

                            if isExpanded {
                                ForEach(groupList) { epEntry in
                                    downloadEntryRow(epEntry)
                                        .padding(.leading, 16)
                                }
                            }
                    }
                case .single(let singleEntry):
                    downloadEntryRow(singleEntry)
                }
            }
        }
    }

    private func downloadEntryRow(_ entry: OfflineDownloadEntry) -> some View {
        HStack(spacing: 14) {
            FramaArtworkView(
                artworkSource: entry.posterArtwork,
                role: .poster,
                authContext: coordinator.activeAuthContext,
                expectedServerID: entry.serverId,
                fallbackTitle: entry.title
            )
            .frame(width: 56, height: 84)
            .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))

            VStack(alignment: .leading, spacing: 4) {
                Text(entry.title)
                    .font(.system(size: 14.5, weight: .semibold))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .lineLimit(1)
                Text(entry.subtitle)
                    .font(.system(size: 12.5))
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .lineLimit(1)

                HStack(spacing: 8) {
                    Text(entry.qualityBadge)
                        .font(.system(size: 10.5, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 7)
                        .padding(.vertical, 2)
                        .background(Color.white.opacity(0.10), in: Capsule())

                    switch entry.state {
                    case .completed:
                        Text("已缓存 · \(entry.formattedSize)")
                            .font(.system(size: 11.5, weight: .medium))
                            .foregroundStyle(ObsidianPalette.watchedMint)
                            .monospacedDigit()
                    case .downloading, .queued:
                        HStack(spacing: 6) {
                            ProgressView().controlSize(.mini)
                            let sizeHint = entry.downloadedBytes > 0 ? " · \(entry.formattedSize)" : ""
                            Text("正在缓存 \(Int((entry.progress * 100).rounded()))%\(sizeHint)")
                                .font(.system(size: 11.5))
                                .foregroundStyle(ObsidianPalette.textSecondary)
                                .monospacedDigit()
                        }
                    case .pausedCellularGuard:
                        Text(entry.errorHint ?? "等待 Wi-Fi 继续下载")
                            .font(.system(size: 11.5))
                            .foregroundStyle(ObsidianPalette.accentGold)
                            .lineLimit(1)
                    case .failed:
                        Text(entry.errorHint ?? "下载中断，请重试")
                            .font(.system(size: 11.5))
                            .foregroundStyle(ObsidianPalette.dangerRose)
                            .lineLimit(1)
                    }
                }
            }

            Spacer(minLength: 8)

            if entry.state == .completed {
                Button {
                    Task { await coordinator.playOfflineEntry(entry) }
                } label: {
                    Label("播放", systemImage: "play.fill")
                        .font(.system(size: 13, weight: .bold))
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .padding(.horizontal, 14)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.ctaFill, in: Capsule())
                }
                .obsidianPrimaryCTAButton()
            } else if entry.state == .downloading || entry.state == .queued {
                Button {
                    offlineManager.cancelDownload(id: entry.id, profileId: coordinator.activeProfileID)
                    coordinator.presentToast("已取消缓存任务")
                } label: {
                    Text("取消")
                        .font(.system(size: 12.5, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .padding(.horizontal, 14)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.bgSurface, in: Capsule())
                }
                .obsidianGlassButton()
            } else if entry.state == .failed || entry.state == .pausedCellularGuard {
                let needsCellularBypassConfirm = (entry.state == .pausedCellularGuard && offlineManager.wifiOnlyDownloads && offlineManager.isOnCellular)
                Button {
                    if needsCellularBypassConfirm {
                        pendingCellularResumeEntry = entry
                    } else {
                        coordinator.retryOfflineDownload(entry)
                    }
                } label: {
                    Text(needsCellularBypassConfirm ? "用流量继续" : "重试")
                        .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.2)
                        .foregroundStyle(needsCellularBypassConfirm ? ObsidianPalette.accentGold : ObsidianPalette.textPrimary)
                        .padding(.horizontal, 14)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.bgSurface, in: Capsule())
                }
                .obsidianGlassButton()
            }

            if !coordinator.isKidsModeActive {
                Button {
                    offlineManager.removeEntry(id: entry.id, profileId: coordinator.activeProfileID)
                } label: {
                    Image(systemName: "trash")
                        .font(.system(size: 14))
                        .foregroundStyle(ObsidianPalette.textMuted)
                        .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
                .help("删除该缓存影片")
                .accessibilityLabel("删除缓存 \(entry.title)")
            }
        }
        .padding(12)
        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
        .contextMenu {
            if entry.state == .completed {
                Button {
                    Task { await coordinator.playOfflineEntry(entry) }
                } label: {
                    Label("离线播放", systemImage: "play.fill")
                }
            }
            if let catalogItem = coordinator.allItems.first(where: { $0.id == entry.itemId }) {
                Button {
                    coordinator.openDetail(for: catalogItem)
                } label: {
                    Label("查看影片详情", systemImage: "info.circle")
                }
            }
            if !coordinator.isKidsModeActive {
                Divider()
                Button(role: .destructive) {
                    offlineManager.removeEntry(id: entry.id, profileId: coordinator.activeProfileID)
                } label: {
                    Label("删除缓存", systemImage: "trash")
                }
            }
        }
    }
}

private struct HeroHorizontalSwipeFallbackModifier: ViewModifier {
    let isEnabled: Bool
    let onNext: () -> Void
    let onPrev: () -> Void

    func body(content: Content) -> some View {
        if isEnabled {
            content.gesture(
                DragGesture(minimumDistance: 24)
                    .onEnded { value in
                        guard abs(value.translation.width) > abs(value.translation.height) * 1.25 else { return }
                        if value.translation.width < -30 {
                            onNext()
                        } else if value.translation.width > 30 {
                            onPrev()
                        }
                    }
            )
        } else {
            content
        }
    }
}

// MARK: - Obsidian Cinema Cold-Start & Library Loading Skeletons (`[B11-P1-02]`)

public struct ObsidianHomeLoadingSkeletonView: View {
    public let isCompactMobile: Bool
    public let horizontalInset: CGFloat
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var pulse = false

    public init(isCompactMobile: Bool, horizontalInset: CGFloat) {
        self.isCompactMobile = isCompactMobile
        self.horizontalInset = horizontalInset
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 26) {
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .fill(ObsidianPalette.bgElevated.opacity(pulse ? 0.88 : 0.56))
                .frame(height: isCompactMobile ? 260 : 340)
                .overlay(alignment: .bottomLeading) {
                    VStack(alignment: .leading, spacing: 12) {
                        RoundedRectangle(cornerRadius: 6).fill(ObsidianPalette.bgSurface).frame(width: 140, height: 18)
                        RoundedRectangle(cornerRadius: 8).fill(ObsidianPalette.bgSurface).frame(width: isCompactMobile ? 220 : 320, height: 32)
                        RoundedRectangle(cornerRadius: 22).fill(ObsidianPalette.bgSurface).frame(width: 124, height: 42)
                    }
                    .padding(24)
                }
                .padding(.horizontal, horizontalInset)
                .padding(.top, isCompactMobile ? 54 : 52)

            ObsidianPosterGridSkeletonView(isCompactMobile: isCompactMobile)
                .padding(.horizontal, horizontalInset)
        }
        .onAppear {
            guard !reduceMotion else { return }
            withAnimation(.easeInOut(duration: 1.05).repeatForever(autoreverses: true)) {
                pulse = true
            }
        }
    }
}

public struct ObsidianPosterGridSkeletonView: View {
    public let isCompactMobile: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var pulse = false

    public init(isCompactMobile: Bool) {
        self.isCompactMobile = isCompactMobile
    }

    public var body: some View {
        let minW: CGFloat = isCompactMobile ? 108 : 156
        let cols = [GridItem(.adaptive(minimum: minW, maximum: minW + 46), spacing: isCompactMobile ? 12 : 18, alignment: .top)]
        LazyVGrid(columns: cols, alignment: .leading, spacing: 20) {
            ForEach(0..<6, id: \.self) { _ in
                VStack(alignment: .leading, spacing: 8) {
                    RoundedRectangle(cornerRadius: 11, style: .continuous)
                        .fill(ObsidianPalette.bgElevated.opacity(pulse ? 0.90 : 0.56))
                        .aspectRatio(2.0 / 3.0, contentMode: .fit)
                    RoundedRectangle(cornerRadius: 4)
                        .fill(ObsidianPalette.bgElevated.opacity(0.75))
                        .frame(height: 13)
                    RoundedRectangle(cornerRadius: 4)
                        .fill(ObsidianPalette.bgCard)
                        .frame(width: 72, height: 11)
                }
            }
        }
        .padding(.vertical, 8)
        .onAppear {
            guard !reduceMotion else { return }
            withAnimation(.easeInOut(duration: 1.05).repeatForever(autoreverses: true)) {
                pulse = true
            }
        }
    }
}
