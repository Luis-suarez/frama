import Foundation
import FramaCoreKit
import SwiftUI

// MARK: - Cinema Media Detail View (Adaptive Desktop/iPad Two-Column & Mobile Single-Column)

private struct DetailScrollOffsetKey: PreferenceKey {
    static let defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = nextValue()
    }
}

public struct CinemaMediaDetailView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    public let item: CinemaCatalogItem
    public let isCompactMobile: Bool
    public let showsInlineTopBackBar: Bool
    public let topSafeClearance: CGFloat
    public let leadingTitleOffset: CGFloat

    @State private var scrolledDownDistance: CGFloat = 0
    @State private var detailViewportWidth: CGFloat = 1024

    public init(
        coordinator: FramaAppCoordinator,
        item: CinemaCatalogItem,
        isCompactMobile: Bool = false,
        showsInlineTopBackBar: Bool = true,
        topSafeClearance: CGFloat = 0,
        leadingTitleOffset: CGFloat = 0
    ) {
        self.coordinator = coordinator
        self.item = item
        self.isCompactMobile = isCompactMobile
        self.showsInlineTopBackBar = showsInlineTopBackBar
        self.topSafeClearance = topSafeClearance
        self.leadingTitleOffset = leadingTitleOffset
    }

    private var activeSource: CinemaMediaSourceOption? {
        item.sources.first(where: { $0.id == coordinator.selectedDetailSourceID }) ?? item.sources.first
    }

    public var body: some View {
        #if os(macOS)
        let showIndicators = true
        #else
        let showIndicators = false
        #endif
        return ZStack(alignment: .top) {
            ScrollView(.vertical, showsIndicators: showIndicators) {
                VStack(alignment: .leading, spacing: 26) {
                    // Widescreen backdrop header dissolving seamlessly into Obsidian bgDeep
                    ZStack(alignment: .bottomLeading) {
                        GeometryReader { scrollGeo in
                            Color.clear.preference(
                                key: DetailScrollOffsetKey.self,
                                value: max(0, -scrollGeo.frame(in: .named("detailScrollSpace")).minY)
                            )
                        }
                        .frame(height: 0)

                        FramaArtworkView(
                            artworkSource: item.backdropArtwork ?? item.posterArtwork,
                            role: .backdrop,
                            authContext: coordinator.activeAuthContext,
                            expectedServerID: item.serverId,
                            fallbackTitle: item.title,
                            focalAlignment: .top
                        )
                        .frame(minHeight: isCompactMobile ? 290 : 372)
                        .frame(maxWidth: .infinity)
                        .clipped()

                        // Avoid double-darkening macOS workbench top scrim (`[R12-B-P2-05]`): only apply heavy top scrim when owning the inline mobile back bar!
                        LinearGradient(
                            stops: [
                                .init(color: Color.black.opacity(showsInlineTopBackBar ? 0.56 : 0.10), location: 0.0),
                                .init(color: Color.black.opacity(showsInlineTopBackBar ? 0.24 : 0.04), location: 0.16),
                                .init(color: Color.clear, location: 0.34),
                                .init(color: ObsidianPalette.bgDeep.opacity(0.66), location: 0.56),
                                .init(color: ObsidianPalette.bgDeep.opacity(0.90), location: 0.80),
                                .init(color: ObsidianPalette.bgDeep, location: 1.0),
                            ],
                            startPoint: .top,
                            endPoint: .bottom
                        )
                        .allowsHitTesting(false)

                        headerTitleAndActions
                            .padding(.top, isCompactMobile ? max(100, topSafeClearance + 52) : 72)
                            .padding(.horizontal, isCompactMobile ? 16 : 28)
                            .padding(.bottom, 8)
                    }

                VStack(alignment: .leading, spacing: 20) {
                    // Unified Technical Spec & Multi-Version Switcher Card (`[R11-A-P2-01]`):
                    // combines version chips + active spec into one crisp card so S01E01 emerges above the fold on iPhone!
                    let detailHInset: CGFloat = isCompactMobile ? 16 : 28
                    if let src = activeSource {
                        VStack(alignment: .leading, spacing: 10) {
                            if item.sources.count > 1 {
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 8) {
                                        ForEach(item.sources) { opt in
                                            let isSelected = opt.id == (coordinator.selectedDetailSourceID ?? item.sources.first?.id)
                                            Button {
                                                coordinator.selectedDetailSourceID = opt.id
                                            } label: {
                                                HStack(spacing: 5) {
                                                    if isSelected {
                                                        Image(systemName: "checkmark.circle.fill")
                                                            .font(.system(size: 11.5, weight: .bold))
                                                            .foregroundStyle(ObsidianPalette.watchedMint)
                                                    }
                                                    Text(opt.label)
                                                        .obsidianFont(size: 12.5, weight: isSelected ? .bold : .medium, maxScale: 1.15)
                                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                                        .lineLimit(1)
                                                }
                                                .padding(.horizontal, 12)
                                                .frame(minHeight: 34)
                                                .background(
                                                    isSelected ? Color.white.opacity(0.16) : ObsidianPalette.bgElevated,
                                                    in: Capsule()
                                                )
                                                .overlay(
                                                    Capsule().strokeBorder(
                                                        isSelected ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline,
                                                        lineWidth: isSelected ? 1.0 : 0.75
                                                    )
                                                )
                                                .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                                            }
                                            .obsidianGlassButton()
                                            .accessibilityAddTraits(isSelected ? [.isButton, .isSelected] : [.isButton])
                                        }
                                    }
                                    .padding(.horizontal, detailHInset)
                                }
                                .padding(.horizontal, -detailHInset)
                            }
                            technicalSpecPlaque(source: src)
                        }
                    }

                    // Synopsis
                    VStack(alignment: .leading, spacing: 8) {
                        Text("剧情简介")
                            .obsidianFont(size: 15, weight: .bold, relativeTo: .headline)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        let synopsisText = item.overview.isEmpty
                            ? (coordinator.isLoadingDetail ? "正在同步剧情简介…" : "暂无剧情简介")
                            : item.overview
                        Text(synopsisText)
                            .obsidianFont(size: 14.5, relativeTo: .body)
                            .lineSpacing(5)
                            .foregroundStyle(item.overview.isEmpty ? ObsidianPalette.textMuted : ObsidianPalette.textSecondary)
                            .frame(maxWidth: isCompactMobile ? .infinity : 820, alignment: .leading)
                    }

                    // Cast & Crew Filmography Links ABOVE long episode list with real portrait avatars (`[UX-04, UX-08]`)!
                    if !item.cast.isEmpty {
                        VStack(alignment: .leading, spacing: 12) {
                            Text("主创与演职员")
                                .font(.system(size: 15, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)

                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 12) {
                                    ForEach(item.cast) { member in
                                        Button {
                                            // Present native Person Filmography Sheet preserving the current detail screen (`[R11-A-P1-05]`)!
                                            coordinator.openPersonFilmography(member)
                                        } label: {
                                            HStack(spacing: 10) {
                                                Group {
                                                    if let avatarURL = member.imageUrl, !avatarURL.isEmpty {
                                                        FramaArtworkView(
                                                            artworkSource: avatarURL,
                                                            role: .poster,
                                                            authContext: coordinator.activeAuthContext,
                                                            expectedServerID: item.serverId,
                                                            fallbackTitle: String(member.name.prefix(1))
                                                        )
                                                        .frame(width: 38, height: 38)
                                                        .clipShape(Circle())
                                                    } else {
                                                        Circle()
                                                            .fill(ObsidianPalette.bgSurface)
                                                            .frame(width: 38, height: 38)
                                                            .overlay(
                                                                Text(String(member.name.prefix(1)))
                                                                    .font(.system(size: 13.5, weight: .bold))
                                                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                                            )
                                                    }
                                                }
                                                .overlay(Circle().strokeBorder(Color.white.opacity(0.14), lineWidth: 0.7))

                                                VStack(alignment: .leading, spacing: 2) {
                                                    Text(member.name)
                                                        .font(.system(size: 13, weight: .semibold))
                                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                                        .lineLimit(1)
                                                    Text(member.roleName)
                                                        .font(.system(size: 11.5))
                                                        .foregroundStyle(ObsidianPalette.textMuted)
                                                        .lineLimit(1)
                                                }
                                            }
                                            .padding(.leading, 8)
                                            .padding(.trailing, 14)
                                            .padding(.vertical, 6)
                                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                            .background(ObsidianPalette.bgElevated, in: Capsule())
                                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                                            .contentShape(Capsule())
                                        }
                                        .obsidianGlassButton()
                                    }
                                }
                                .padding(.horizontal, detailHInset)
                            }
                            .padding(.horizontal, -detailHInset)
                        }
                    }

                    // Multi-Season Segmented Picker & Episode Still List
                    if item.kind == .series && (!item.seasons.isEmpty || !item.seasonDescriptors.isEmpty) {
                        seasonAndEpisodeSection
                    }

                    Spacer(minLength: isCompactMobile ? 104 : 44)
                }
                .padding(.horizontal, isCompactMobile ? 16 : 28)
                }
            }
            .coordinateSpace(name: "detailScrollSpace")
            .onPreferenceChange(DetailScrollOffsetKey.self) { offset in
                scrolledDownDistance = offset
                #if os(macOS)
                let pastHeader = offset > 110
                if coordinator.isMacHeroScrolledPastHeader != pastHeader {
                    coordinator.isMacHeroScrolledPastHeader = pastHeader
                }
                #endif
            }
            .background(
                GeometryReader { geo in
                    Color.clear
                        .onAppear { detailViewportWidth = geo.size.width }
                        .onChange(of: geo.size.width) { _, w in detailViewportWidth = w }
                }
            )

            // Pinned Sticky Frosted Top Navigation Row on iOS/iPadOS (`[B9-P1-05]`):
            // NEVER scrolls away, and smoothly reveals frosted glass + title when scrolled past hero!
            if showsInlineTopBackBar {
                let showStickyGlass = scrolledDownDistance > 118
                let safeTopPad = max(isCompactMobile ? 48 : 18, topSafeClearance)
                HStack(spacing: 10) {
                    Button {
                        coordinator.popDetailNavigation()
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: "chevron.left")
                                .font(.system(size: 13, weight: .bold))
                            Text("返回")
                                .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                        }
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 14)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(
                            Capsule()
                                .fill(.ultraThinMaterial)
                                .overlay(Capsule().fill(Color.black.opacity(0.38)))
                        )
                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                    }
                    .obsidianGlassButton()

                    if showStickyGlass {
                        Text(item.title)
                            .obsidianFont(size: 14.5, weight: .bold, maxScale: 1.15)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .lineLimit(1)
                            .transition(.opacity)
                    } else if coordinator.isLoadingDetail {
                        HStack(spacing: 6) {
                            ProgressView().controlSize(.small)
                            Text("正在同步片源信息…")
                                .obsidianFont(size: 12, weight: .medium, maxScale: 1.15)
                                .foregroundStyle(ObsidianPalette.textSecondary)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(.ultraThinMaterial, in: Capsule())
                    }
                    Spacer()

                    // Trailing More Actions Menu (houses low-frequency "从头播放" cleanly so primary action rows stay uncluttered `[A-P1-05]`)
                    let targetRestartEpTop = (item.kind == .series) ? coordinator.preferredResumeEpisode(for: item) : nil
                    let hasResumeTop = (targetRestartEpTop != nil)
                        ? ((targetRestartEpTop!.watchedSec > 30) && !targetRestartEpTop!.isPlayed)
                        : (item.resumePositionSec > 30 && !item.isWatched)
                    Menu {
                        if hasResumeTop {
                            Button {
                                Task { await coordinator.startPlayback(item: item, episode: targetRestartEpTop, restartFromZero: true) }
                            } label: {
                                Label(
                                    targetRestartEpTop.map { "从头播放 \($0.codeLabel)" } ?? "从头播放",
                                    systemImage: "gobackward"
                                )
                            }
                        }
                        Button {
                            coordinator.toggleFavorite(itemID: item.id)
                        } label: {
                            Label(item.isFavorite ? "取消收藏" : "加入收藏", systemImage: item.isFavorite ? "heart.slash" : "heart")
                        }
                        Button {
                            coordinator.toggleWatched(itemID: item.id)
                        } label: {
                            Label(item.isWatched ? "标为未看" : "标为已看", systemImage: item.isWatched ? "arrow.uturn.backward.circle" : "checkmark.circle")
                        }
                    } label: {
                        Image(systemName: "ellipsis")
                            .font(.system(size: 14, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                            .background(
                                Circle()
                                    .fill(.ultraThinMaterial)
                                    .overlay(Circle().fill(Color.black.opacity(0.38)))
                            )
                            .overlay(Circle().strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("更多影片操作")
                }
                .padding(.leading, (isCompactMobile ? 16 : 28) + leadingTitleOffset)
                .padding(.trailing, isCompactMobile ? 16 : 28)
                .padding(.top, safeTopPad)
                .padding(.bottom, 8)
                .background(
                    ZStack {
                        if showStickyGlass {
                            Rectangle().fill(.ultraThinMaterial)
                            Rectangle().fill(ObsidianPalette.bgDeep.opacity(0.84))
                        } else {
                            LinearGradient(
                                colors: [ObsidianPalette.bgDeep.opacity(0.62), Color.clear],
                                startPoint: .top,
                                endPoint: .bottom
                            )
                        }
                    }
                    .ignoresSafeArea(edges: .top)
                )
                .overlay(alignment: .bottom) {
                    if showStickyGlass {
                        Rectangle().fill(ObsidianPalette.borderHairline).frame(height: 0.6)
                    }
                }
            }
        }
        .ignoresSafeArea(edges: .top)
        .background(ObsidianPalette.bgDeep)
        .cinemaInteractiveEdgePop(isEnabled: showsInlineTopBackBar, identity: item.id) {
            coordinator.popDetailNavigation()
        }
    }

    private var headerTitleAndActions: some View {
        HStack(alignment: .bottom, spacing: 22) {
            if !isCompactMobile {
                FramaArtworkView(
                    artworkSource: item.posterArtwork,
                    role: .poster,
                    authContext: coordinator.activeAuthContext,
                    expectedServerID: item.serverId,
                    fallbackTitle: item.title
                )
                .frame(width: 144, height: 216)
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.9))
                .shadow(color: Color.black.opacity(0.55), radius: 18, x: 0, y: 8)
            }

            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    if let hdr = item.hdrBadge {
                        Text(hdr)
                            .font(.system(size: 10.5, weight: .bold, design: .rounded))
                            .tracking(0.3)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3)
                            .background(
                                Color(red: 10 / 255.0, green: 10 / 255.0, blue: 14 / 255.0).opacity(0.82),
                                in: RoundedRectangle(cornerRadius: 6, style: .continuous)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: 6, style: .continuous)
                                    .strokeBorder(Color.white.opacity(0.22), lineWidth: 0.7)
                            )
                    }
                    let friendlyRating: String = {
                        switch item.contentRating.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() {
                        case "G", "TV-G", "TV-Y", "TV-Y7", "U": return "全年龄"
                        case "PG", "TV-PG": return "家长指导"
                        case "": return ""
                        default: return item.contentRating
                        }
                    }()
                    let ratingSegment = friendlyRating.isEmpty ? "" : " · \(friendlyRating)"
                    let detailRatingSuffix = item.communityRating > 0.05 ? " · ★ \(String(format: "%.1f", item.communityRating))" : ""
                    Text("\(String(item.year))\(ratingSegment) · \(item.runtimeText)\(detailRatingSuffix)")
                        .obsidianFont(size: 13, weight: .semibold, maxScale: 1.3)
                        .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.96))
                        .monospacedDigit()
                        .lineLimit(1)
                        .cinemaDualTextShadow(intensity: 0.95)
                }

                // Balanced 2-line limit handles ultra-long CJK + English archival titles cleanly
                Text(item.title)
                    .obsidianFont(size: isCompactMobile ? 22 : 30, weight: .bold, relativeTo: .title, maxScale: 1.25)
                    .lineSpacing(2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .lineLimit(2)
                    .frame(maxWidth: 740, alignment: .leading)
                    .cinemaDualTextShadow(intensity: 0.92)

                if let orig = item.originalTitle, !orig.isEmpty {
                    Text(orig)
                        .obsidianFont(size: 13, weight: .medium, relativeTo: .subheadline, maxScale: 1.25)
                        .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.86))
                        .lineLimit(2)
                        .cinemaDualTextShadow(intensity: 0.86)
                }

                // Action Row: Full natural labels on BOTH iPhone & iPad/macOS (zero awkward abbreviations or mystery icon-only circles `[A-P1-05]`)
                let targetRestartEp = (item.kind == .series) ? coordinator.preferredResumeEpisode(for: item) : nil
                let hasInProgressResume = (targetRestartEp != nil)
                    ? ((targetRestartEp!.watchedSec > 30) && !targetRestartEp!.isPlayed)
                    : (item.resumePositionSec > 30 && !item.isWatched)
                let downloaded = coordinator.offlineManager.isDownloaded(
                    serverId: item.serverId,
                    itemId: item.id,
                    profileId: coordinator.activeProfileID,
                    isKidsMode: coordinator.isKidsModeActive
                )
                let isMultiEpisodeSeries = item.kind == .series && !(item.seasons[coordinator.selectedDetailSeason] ?? []).isEmpty

                if isCompactMobile {
                    // iPhone Portrait 2-Row Action Layout: Full-width Primary CTA + 3 full-label capsules ("已收藏" / "标为已看" / "离线缓存");
                    // low-frequency "从头播放" lives in top-right `···` menu & primary CTA contextMenu!
                    VStack(alignment: .leading, spacing: 10) {
                        Button {
                            Task { await coordinator.startPlayback(item: item) }
                        } label: {
                            HStack(spacing: 8) {
                                Image(systemName: "play.fill")
                                    .font(.system(size: 13.5, weight: .bold))
                                Text(primaryPlayButtonTitle)
                                    .obsidianFont(size: 14.5, weight: .bold, maxScale: 1.2)
                                    .lineLimit(1)
                            }
                            .foregroundStyle(ObsidianPalette.ctaText)
                            .frame(maxWidth: .infinity)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.ctaFill, in: Capsule())
                            .shadow(color: Color.black.opacity(0.35), radius: 10, x: 0, y: 4)
                        }
                        .obsidianPrimaryCTAButton()
                        .contextMenu {
                            if hasInProgressResume {
                                Button {
                                    Task { await coordinator.startPlayback(item: item, episode: targetRestartEp, restartFromZero: true) }
                                } label: {
                                    Label(targetRestartEp.map { "从头播放 \($0.codeLabel)" } ?? "从头播放", systemImage: "gobackward")
                                }
                            }
                        }

                        HStack(spacing: 8) {
                            Button {
                                coordinator.toggleFavorite(itemID: item.id)
                            } label: {
                                HStack(spacing: 5) {
                                    Image(systemName: item.isFavorite ? "heart.fill" : "heart")
                                        .font(.system(size: 13.5, weight: .semibold))
                                    Text(item.isFavorite ? "已收藏" : "收藏")
                                        .obsidianFont(size: 13, weight: .semibold, maxScale: 1.15)
                                        .lineLimit(1)
                                }
                                .foregroundStyle(item.isFavorite ? ObsidianPalette.favoriteRose : ObsidianPalette.textPrimary)
                                .frame(maxWidth: .infinity)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.bgElevated, in: Capsule())
                                .overlay(
                                    Capsule().strokeBorder(
                                        item.isFavorite ? ObsidianPalette.favoriteRose.opacity(0.34) : ObsidianPalette.borderHairline,
                                        lineWidth: 0.8
                                    )
                                )
                            }
                            .obsidianGlassButton()
                            .accessibilityLabel(item.isFavorite ? "取消收藏" : "加入收藏")

                            Button {
                                coordinator.toggleWatched(itemID: item.id)
                            } label: {
                                HStack(spacing: 5) {
                                    Image(systemName: item.isWatched ? "checkmark.circle.fill" : "checkmark.circle")
                                        .font(.system(size: 13.5, weight: .semibold))
                                    Text(item.isWatched ? "已看" : "标为已看")
                                        .obsidianFont(size: 13, weight: .semibold, maxScale: 1.15)
                                        .lineLimit(1)
                                }
                                .foregroundStyle(item.isWatched ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                                .frame(maxWidth: .infinity)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.bgElevated, in: Capsule())
                                .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                            }
                            .obsidianGlassButton()
                            .accessibilityLabel(item.isWatched ? "标记为未看" : "标为已看")

                            detailOfflineDownloadControl(
                                downloaded: downloaded,
                                isMultiEpisodeSeries: isMultiEpisodeSeries,
                                compactCapsule: true,
                                expandFullWidth: true
                            )
                        }
                    }
                    .padding(.top, 8)
                } else {
                    // Wide Desktop & iPad: ALWAYS preserve self-explanatory text labels; only allow the restart-omitted
                    // compact row when `showsInlineTopBackBar` provides the top-right `···` menu (NEVER drop Restart on macOS 960-1100pt `[R12-B-P1-02]`)!
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 10) {
                            detailPrimaryPlayButton
                            if hasInProgressResume {
                                detailRestartButton(targetEp: targetRestartEp, compactIconOnly: false)
                            }
                            detailFavoriteButton(compactIconOnly: false)
                            detailWatchedButton(compactIconOnly: false)
                            detailOfflineDownloadControl(
                                downloaded: downloaded,
                                isMultiEpisodeSeries: isMultiEpisodeSeries,
                                compactCapsule: true
                            )
                        }
                        if showsInlineTopBackBar {
                            HStack(spacing: 9) {
                                detailPrimaryPlayButton
                                detailFavoriteButton(compactIconOnly: false)
                                detailWatchedButton(compactIconOnly: false)
                                detailOfflineDownloadControl(
                                    downloaded: downloaded,
                                    isMultiEpisodeSeries: isMultiEpisodeSeries,
                                    compactCapsule: true
                                )
                            }
                        }
                        VStack(alignment: .leading, spacing: 9) {
                            HStack(spacing: 9) {
                                detailPrimaryPlayButton
                                if hasInProgressResume {
                                    detailRestartButton(targetEp: targetRestartEp, compactIconOnly: false)
                                }
                            }
                            HStack(spacing: 9) {
                                detailFavoriteButton(compactIconOnly: false)
                                detailWatchedButton(compactIconOnly: false)
                                detailOfflineDownloadControl(
                                    downloaded: downloaded,
                                    isMultiEpisodeSeries: isMultiEpisodeSeries,
                                    compactCapsule: true
                                )
                            }
                        }
                    }
                    .padding(.top, 8)
                }
            }
        }
    }

    private var detailHasInProgressResume: Bool {
        let targetRestartEp = (item.kind == .series) ? coordinator.preferredResumeEpisode(for: item) : nil
        return (targetRestartEp != nil)
            ? ((targetRestartEp!.watchedSec > 30) && !targetRestartEp!.isPlayed)
            : (item.resumePositionSec > 30 && !item.isWatched)
    }

    private var detailPrimaryPlayButton: some View {
        Button {
            Task { await coordinator.startPlayback(item: item) }
        } label: {
            HStack(spacing: 8) {
                Image(systemName: "play.fill")
                    .font(.system(size: 13.5, weight: .bold))
                Text(primaryPlayButtonTitle)
                    .obsidianFont(size: 14, weight: .bold, maxScale: 1.2)
                    .lineLimit(1)
            }
            .foregroundStyle(ObsidianPalette.ctaText)
            .padding(.horizontal, 20)
            .frame(minHeight: ObsidianMetrics.minTouchTarget)
            .background(ObsidianPalette.ctaFill, in: Capsule())
            .shadow(color: Color.black.opacity(0.35), radius: 10, x: 0, y: 4)
        }
        .obsidianPrimaryCTAButton()
        .contextMenu {
            Button {
                Task { await coordinator.startPlayback(item: item) }
            } label: {
                Label(primaryPlayButtonTitle, systemImage: "play.fill")
            }
            if detailHasInProgressResume {
                let targetRestartEp = (item.kind == .series) ? coordinator.preferredResumeEpisode(for: item) : nil
                Button {
                    Task { await coordinator.startPlayback(item: item, episode: targetRestartEp, restartFromZero: true) }
                } label: {
                    Label(targetRestartEp.map { "从头播放 \($0.codeLabel)" } ?? "从头播放", systemImage: "gobackward")
                }
            }
        }
    }

    @ViewBuilder
    private func detailRestartButton(targetEp: CinemaEpisodeDescriptor?, compactIconOnly: Bool) -> some View {
        let restartTitle = targetEp.map { "从头播放 \($0.codeLabel)" } ?? "从头播放"
        Button {
            Task { await coordinator.startPlayback(item: item, episode: targetEp, restartFromZero: true) }
        } label: {
            if compactIconOnly {
                Image(systemName: "gobackward")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgElevated, in: Circle())
                    .overlay(Circle().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
            } else {
                Label(restartTitle, systemImage: "gobackward")
                    .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                    .lineLimit(1)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .padding(.horizontal, 14)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgElevated, in: Capsule())
                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
            }
        }
        .obsidianGlassButton()
        .help(restartTitle)
        .accessibilityLabel(restartTitle)
    }

    @ViewBuilder
    private func detailFavoriteButton(compactIconOnly: Bool) -> some View {
        Button {
            coordinator.toggleFavorite(itemID: item.id)
        } label: {
            if compactIconOnly {
                Image(systemName: item.isFavorite ? "heart.fill" : "heart")
                    .font(.system(size: 15.5, weight: .semibold))
                    .foregroundStyle(item.isFavorite ? ObsidianPalette.favoriteRose : ObsidianPalette.textPrimary)
                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgElevated, in: Circle())
                    .overlay(
                        Circle().strokeBorder(
                            item.isFavorite ? ObsidianPalette.favoriteRose.opacity(0.34) : ObsidianPalette.borderHairline,
                            lineWidth: 0.8
                        )
                    )
            } else {
                Label(item.isFavorite ? "已收藏" : "收藏", systemImage: item.isFavorite ? "heart.fill" : "heart")
                    .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                    .lineLimit(1)
                    .foregroundStyle(item.isFavorite ? ObsidianPalette.favoriteRose : ObsidianPalette.textPrimary)
                    .padding(.horizontal, 14)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgElevated, in: Capsule())
                    .overlay(
                        Capsule().strokeBorder(
                            item.isFavorite ? ObsidianPalette.favoriteRose.opacity(0.30) : ObsidianPalette.borderHairline,
                            lineWidth: 0.8
                        )
                    )
            }
        }
        .obsidianGlassButton()
        .help(item.isFavorite ? "取消收藏" : "收藏")
        .accessibilityLabel(item.isFavorite ? "已收藏" : "收藏")
    }

    @ViewBuilder
    private func detailWatchedButton(compactIconOnly: Bool) -> some View {
        Button {
            coordinator.toggleWatched(itemID: item.id)
        } label: {
            if compactIconOnly {
                Image(systemName: item.isWatched ? "checkmark.circle.fill" : "checkmark.circle")
                    .font(.system(size: 15.5, weight: .semibold))
                    .foregroundStyle(item.isWatched ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgElevated, in: Circle())
                    .overlay(Circle().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
            } else {
                Label(item.isWatched ? "已看" : "标为已看", systemImage: item.isWatched ? "checkmark.circle.fill" : "checkmark.circle")
                    .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                    .lineLimit(1)
                    .foregroundStyle(item.isWatched ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                    .padding(.horizontal, 14)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.bgElevated, in: Capsule())
                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
            }
        }
        .obsidianGlassButton()
        .help(item.isWatched ? "已看" : "标为已看")
        .accessibilityLabel(item.isWatched ? "已看" : "标为已看")
    }

    @ViewBuilder
    private func detailOfflineDownloadControl(
        downloaded: Bool,
        isMultiEpisodeSeries: Bool,
        compactCapsule: Bool,
        expandFullWidth: Bool = false
    ) -> some View {
        if isMultiEpisodeSeries {
            Menu {
                Button {
                    coordinator.downloadToOfflineCache(item: item)
                } label: {
                    Label("缓存当前待看剧集", systemImage: "arrow.down.circle")
                }
                Button {
                    coordinator.downloadWholeSeasonToOfflineCache(
                        item: item,
                        seasonNumber: coordinator.selectedDetailSeason
                    )
                } label: {
                    Label("缓存第 \(coordinator.selectedDetailSeason) 季全部剧集", systemImage: "square.stack.3d.down.right")
                }
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: downloaded ? "arrow.down.circle.fill" : "arrow.down.circle")
                        .font(.system(size: 14.5, weight: .semibold))
                    if compactCapsule {
                        Text("缓存")
                            .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                            .lineLimit(1)
                    }
                    Image(systemName: "chevron.down")
                        .font(.system(size: 8.5, weight: .bold))
                        .opacity(0.72)
                }
                .foregroundStyle(downloaded ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                .padding(.horizontal, expandFullWidth ? 10 : (compactCapsule ? 14 : 12))
                .frame(maxWidth: expandFullWidth ? .infinity : nil)
                .frame(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget)
                .background(ObsidianPalette.bgElevated, in: Capsule())
                .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                .contentShape(Capsule())
            }
            #if os(macOS)
            .menuStyle(.button)
            .menuIndicator(.hidden)
            #endif
            .obsidianGlassButton()
            .help("缓存当前剧集或整季到本地")
            .accessibilityLabel("缓存剧集菜单")
        } else {
            Button {
                coordinator.downloadToOfflineCache(item: item)
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: downloaded ? "arrow.down.circle.fill" : "arrow.down.circle")
                        .font(.system(size: 15, weight: .semibold))
                    if compactCapsule {
                        Text(downloaded ? "已缓存" : "离线缓存")
                            .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                            .lineLimit(1)
                    }
                }
                .foregroundStyle(downloaded ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                .padding(.horizontal, expandFullWidth ? 10 : (compactCapsule ? 14 : 0))
                .frame(maxWidth: expandFullWidth ? .infinity : nil)
                .frame(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget)
                .background(ObsidianPalette.bgElevated, in: Capsule())
                .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                .contentShape(Capsule())
            }
            .obsidianGlassButton()
            .help(downloaded ? "已离线缓存" : "缓存影片到本地")
            .accessibilityLabel(downloaded ? "已离线缓存" : "缓存影片到本地")
        }
    }

    private var primaryPlayButtonTitle: String {
        if item.kind == .series, let targetEp = coordinator.preferredResumeEpisode(for: item) {
            if targetEp.watchedSec > 30 && !targetEp.isPlayed {
                return "继续播放 \(targetEp.codeLabel)"
            }
            return "播放 \(targetEp.codeLabel)"
        }
        if let epLabel = item.resumeEpisodeLabel, item.resumePositionSec > 30 && !item.isWatched {
            let shortCode = epLabel.components(separatedBy: " ").first ?? "续播"
            return "继续播放 \(shortCode)"
        }
        if item.resumePositionSec > 30 && !item.isWatched {
            return "继续播放 · \(item.remainingMinutesText)"
        }
        return "立即播放"
    }

    @ViewBuilder
    private func technicalSpecPlaque(source: CinemaMediaSourceOption) -> some View {
        let bitrateInfo = source.bitrateMbps > 0.05
            ? "\(source.videoCodec) · \(String(format: "%.1f\u{00A0}Mbps", source.bitrateMbps)) (\(source.fileSizeText))"
            : "\(source.videoCodec) · \(source.fileSizeText)"
        let dynamicText: String = {
            guard let hdr = source.dynamicRangeBadge?.trimmingCharacters(in: .whitespacesAndNewlines), !hdr.isEmpty else {
                return "\(source.resolutionBadge) · 标准动态范围"
            }
            if hdr.caseInsensitiveCompare(source.resolutionBadge) == .orderedSame {
                return source.resolutionBadge
            }
            return "\(source.resolutionBadge) · \(hdr)"
        }()
        if isCompactMobile {
            // Subtractive high-density spec capsule strip on iPhone so Synopsis & Episodes emerge above the fold (`[A-15]`)!
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 8) {
                    Image(systemName: "sparkles.rectangle.stack")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textMuted)
                    Text(dynamicText)
                        .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .lineLimit(1)
                    Spacer(minLength: 4)
                    Text(source.container)
                        .obsidianFont(size: 11, weight: .bold, design: .monospaced, maxScale: 1.15)
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .padding(.horizontal, 7)
                        .padding(.vertical, 2)
                        .background(Color.white.opacity(0.08), in: Capsule())
                }
                Text("\(source.audioSummary)  ·  \(bitrateInfo)")
                    .obsidianFont(size: 12, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .lineLimit(2)
            }
            .padding(.horizontal, 13)
            .padding(.vertical, 10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.75))
        } else {
            // Balanced full-width 3-column equal-height grid — 0pt right-edge flush with 2-column episodes below (`[B-P2-01, A-P2-01]`)!
            let specCols = [
                GridItem(.flexible(), spacing: 10),
                GridItem(.flexible(), spacing: 10),
                GridItem(.flexible(), spacing: 10),
            ]
            LazyVGrid(columns: specCols, spacing: 10) {
                specCell(
                    icon: "sparkles.rectangle.stack",
                    label: "分辨率与动态范围",
                    value: dynamicText
                )
                specCell(
                    icon: "hifispeaker.2",
                    label: "音轨与字幕",
                    value: source.audioSummary
                )
                specCell(
                    icon: "film.stack",
                    label: "视频编码与规格",
                    value: bitrateInfo
                )
            }
        }
    }

    private func specCell(icon: String, label: String, value: String) -> some View {
        HStack(spacing: 10) {
            Image(systemName: icon)
                .font(.system(size: 15.5, weight: .semibold))
                .foregroundStyle(ObsidianPalette.textSecondary)
                .frame(width: 28)
            VStack(alignment: .leading, spacing: 2) {
                Text(label)
                    .obsidianFont(size: 11, weight: .medium, relativeTo: .caption, maxScale: 1.25)
                    .foregroundStyle(ObsidianPalette.textMuted)
                Text(value)
                    .obsidianFont(size: 12.5, weight: .semibold, relativeTo: .subheadline, maxScale: 1.25)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .lineLimit(2)
            }
            Spacer(minLength: 0)
        }
        .padding(12)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
    }

    private var seasonAndEpisodeSection: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 12) {
                Text("分季选集")
                    .font(.system(size: 16, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .fixedSize(horizontal: true, vertical: false)

                Spacer(minLength: 8)

                // Always enable horizontal scrolling on compact mobile (prevents 5-6 season overflow `[A-R2-P1-2]`)!
                if !isCompactMobile && item.sortedSeasonNumbers.count <= 6 {
                    HStack(spacing: 6) {
                        ForEach(item.sortedSeasonNumbers, id: \.self) { seasonNum in
                            seasonChipButton(seasonNum)
                        }
                    }
                } else {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            ForEach(item.sortedSeasonNumbers, id: \.self) { seasonNum in
                                seasonChipButton(seasonNum)
                            }
                        }
                    }
                }
            }

            let episodes = item.seasons[coordinator.selectedDetailSeason] ?? []
            if episodes.isEmpty {
                if let errMsg = coordinator.seasonLoadErrorBySeason[coordinator.selectedDetailSeason] {
                    HStack(spacing: 10) {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundStyle(ObsidianPalette.dangerRose)
                        Text("读取第 \(coordinator.selectedDetailSeason) 季失败：\(errMsg)")
                            .obsidianFont(size: 13, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                        Spacer()
                        if coordinator.requiresReauthenticationServerID != nil && !coordinator.isKidsModeActive {
                            Button {
                                coordinator.openReauthenticationSheet()
                            } label: {
                                Text("重新验证账号")
                                    .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.ctaText)
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.ctaFill, in: Capsule())
                                    .contentShape(Capsule())
                            }
                            .obsidianPrimaryCTAButton()
                        } else {
                            Button {
                                coordinator.selectSeason(coordinator.selectedDetailSeason, forceReload: true)
                            } label: {
                                Text("重试")
                                    .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.bgElevated, in: Capsule())
                                    .contentShape(Capsule())
                            }
                            .obsidianGlassButton()
                        }
                    }
                    .padding(.vertical, 12)
                } else if coordinator.loadingSeasonNumber == coordinator.selectedDetailSeason || coordinator.isLoadingDetail {
                    HStack(spacing: 8) {
                        ProgressView().controlSize(.small)
                        Text("正在读取第 \(coordinator.selectedDetailSeason) 季分集列表…")
                            .obsidianFont(size: 13, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                    }
                    .padding(.vertical, 16)
                } else {
                    HStack(spacing: 10) {
                        Text("第 \(coordinator.selectedDetailSeason) 季暂无可用分集")
                            .obsidianFont(size: 13, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textMuted)
                        if item.isLiveCoreItem {
                            Button {
                                coordinator.selectSeason(coordinator.selectedDetailSeason, forceReload: true)
                            } label: {
                                Text("重新读取")
                                    .obsidianFont(size: 12, weight: .semibold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.bgElevated, in: Capsule())
                                    .contentShape(Capsule())
                            }
                            .obsidianGlassButton()
                        }
                    }
                    .padding(.vertical, 12)
                }
            } else {
                // Width-adaptive 2-column grid ONLY when detail width >= 1040pt so episode titles retain ample room (`[R13-B-P2-04]`)!
                let episodeCols = (!isCompactMobile && detailViewportWidth >= 1040)
                    ? [GridItem(.flexible(), spacing: 14), GridItem(.flexible(), spacing: 14)]
                    : [GridItem(.flexible())]
                LazyVGrid(columns: episodeCols, alignment: .leading, spacing: 10) {
                    ForEach(episodes) { ep in
                        let epDownloaded = coordinator.offlineManager.isDownloaded(
                            serverId: item.serverId,
                            itemId: item.id,
                            episodeId: ep.id,
                            profileId: coordinator.activeProfileID,
                            isKidsMode: coordinator.isKidsModeActive
                        )
                        HStack(spacing: 8) {
                            // Primary non-nested Episode Play Button
                            Button {
                                Task { await coordinator.startPlayback(item: item, episode: ep) }
                            } label: {
                                HStack(spacing: 14) {
                                    ZStack(alignment: .bottomLeading) {
                                        FramaArtworkView(
                                            artworkSource: ep.stillArtwork ?? item.backdropArtwork,
                                            role: .backdrop,
                                            authContext: coordinator.activeAuthContext,
                                            expectedServerID: item.serverId,
                                            fallbackTitle: ep.codeLabel
                                        )
                                        .frame(width: isCompactMobile ? 104 : 152, height: isCompactMobile ? 59 : 86)

                                        // Subtle top edge vignette prevents bright snow/sky stills from washing out the upper card border (`[B-P2-04]`)
                                        LinearGradient(
                                            colors: [Color.black.opacity(0.24), Color.clear],
                                            startPoint: .top,
                                            endPoint: .bottom
                                        )
                                        .frame(height: 16)
                                        .frame(maxHeight: .infinity, alignment: .top)
                                        .allowsHitTesting(false)

                                        if ep.progressFraction > 0.01 && !ep.isPlayed {
                                            LinearGradient(
                                                colors: [Color.clear, Color.black.opacity(0.70)],
                                                startPoint: .top,
                                                endPoint: .bottom
                                            )
                                            .frame(height: 16)
                                            .frame(maxHeight: .infinity, alignment: .bottom)

                                            GeometryReader { g in
                                                ZStack(alignment: .leading) {
                                                    Rectangle().fill(Color.black.opacity(0.82))
                                                    Rectangle().fill(ObsidianPalette.accentGold).frame(width: g.size.width * ep.progressFraction)
                                                }
                                            }
                                            .frame(height: 4)
                                            .overlay(alignment: .top) {
                                                Rectangle().fill(Color.black.opacity(0.65)).frame(height: 0.8)
                                            }
                                            .frame(maxHeight: .infinity, alignment: .bottom)
                                        }
                                    }
                                    .frame(width: isCompactMobile ? 104 : 152, height: isCompactMobile ? 59 : 86)
                                    .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 9, style: .continuous)
                                            .strokeBorder(Color.white.opacity(0.14), lineWidth: 0.75)
                                    )

                                    VStack(alignment: .leading, spacing: 4) {
                                        if isCompactMobile {
                                            // 3-tier mobile episode cell eliminates `S01E0 / 1` orphan wrapping & `轨道...` truncation (`[A-02]`)!
                                            HStack(spacing: 6) {
                                                Text(ep.codeLabel)
                                                    .obsidianFont(size: 11.5, weight: .bold, design: .monospaced, maxScale: 1.15)
                                                    .foregroundStyle(ObsidianPalette.accentGold)
                                                    .fixedSize(horizontal: true, vertical: false)
                                                if ep.isPlayed {
                                                    Image(systemName: "checkmark.circle.fill")
                                                        .font(.system(size: 12))
                                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                                }
                                                Spacer(minLength: 4)
                                                Text("\(max(1, Int((ep.durationSec / 60).rounded()))) 分钟")
                                                    .obsidianFont(size: 11.5, maxScale: 1.15)
                                                    .foregroundStyle(ObsidianPalette.textMuted)
                                                    .monospacedDigit()
                                                    .fixedSize(horizontal: true, vertical: false)
                                            }
                                            Text(ep.title)
                                                .obsidianFont(size: 14, weight: .semibold, maxScale: 1.2)
                                                .foregroundStyle(ObsidianPalette.textPrimary)
                                                .lineLimit(2)
                                                .multilineTextAlignment(.leading)
                                        } else {
                                            HStack(spacing: 8) {
                                                Text(ep.codeLabel)
                                                    .obsidianFont(size: 12, weight: .bold, design: .monospaced, maxScale: 1.2)
                                                    .foregroundStyle(ObsidianPalette.textSecondary)
                                                    .fixedSize(horizontal: true, vertical: false)
                                                Text(ep.title)
                                                    .obsidianFont(size: 14, weight: .semibold, maxScale: 1.22)
                                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                                    .lineLimit(1)
                                                Spacer()
                                                if ep.isPlayed {
                                                    Image(systemName: "checkmark.circle.fill")
                                                        .font(.system(size: 13))
                                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                                }
                                                Text("\(max(1, Int((ep.durationSec / 60).rounded()))) 分钟")
                                                    .obsidianFont(size: 12, maxScale: 1.18)
                                                    .foregroundStyle(ObsidianPalette.textMuted)
                                                    .monospacedDigit()
                                                    .fixedSize(horizontal: true, vertical: false)
                                            }
                                        }

                                        Text(ep.overview)
                                            .obsidianFont(size: 12.5, maxScale: 1.22)
                                            .foregroundStyle(ObsidianPalette.textSecondary)
                                            .lineLimit(2)
                                            .multilineTextAlignment(.leading)
                                    }
                                }
                                .contentShape(Rectangle())
                            }
                            .obsidianRowButton(cornerRadius: 10)

                            // Sibling non-nested Per-Episode Offline Download Button (>= 44x44pt)
                            let epOfflineEntry = coordinator.offlineManager.activeEntry(
                            serverId: item.serverId,
                            itemId: item.id,
                            episodeId: ep.id,
                            profileId: coordinator.activeProfileID,
                            isKidsMode: coordinator.isKidsModeActive
                        )
                        let isEpDownloading = (epOfflineEntry?.state == .downloading || epOfflineEntry?.state == .queued)
                        Button {
                            if isEpDownloading {
                                coordinator.openDownloadsSection()
                            } else {
                                coordinator.downloadToOfflineCache(item: item, episode: ep)
                            }
                        } label: {
                            if isEpDownloading {
                                ZStack {
                                    Circle()
                                        .stroke(Color.white.opacity(0.18), lineWidth: 2)
                                        .frame(width: 18, height: 18)
                                    Circle()
                                        .trim(from: 0, to: CGFloat(max(0.08, min(0.98, epOfflineEntry?.progress ?? 0.1))))
                                        .stroke(ObsidianPalette.accentGold, style: StrokeStyle(lineWidth: 2, lineCap: .round))
                                        .rotationEffect(.degrees(-90))
                                        .frame(width: 18, height: 18)
                                }
                                .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                            } else {
                                Image(systemName: epDownloaded ? "arrow.down.circle.fill" : (epOfflineEntry?.state == .pausedCellularGuard ? "pause.circle" : "arrow.down.circle"))
                                    .font(.system(size: 16, weight: .medium))
                                    .foregroundStyle(epDownloaded ? ObsidianPalette.watchedMint : (epOfflineEntry?.state == .pausedCellularGuard ? ObsidianPalette.accentGold : ObsidianPalette.textSecondary))
                                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                    .contentShape(Rectangle())
                            }
                        }
                        .obsidianGlassButton()
                        .help(epDownloaded ? "已缓存该集" : (isEpDownloading ? "正在缓存（点击查看进度）" : "离线缓存该集"))
                        .accessibilityLabel(epDownloaded ? "\(ep.codeLabel) 已缓存" : (isEpDownloading ? "\(ep.codeLabel) 正在缓存 \(Int(((epOfflineEntry?.progress ?? 0) * 100).rounded()))%" : "缓存 \(ep.codeLabel)"))
                        }
                        .padding(10)
                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                        .contextMenu {
                            Button {
                                Task { await coordinator.startPlayback(item: item, episode: ep) }
                            } label: {
                                Label("播放本集", systemImage: "play.fill")
                            }
                            Button {
                                coordinator.toggleEpisodeWatched(
                                    seriesID: item.id,
                                    seasonNumber: ep.seasonNumber,
                                    episodeID: ep.id
                                )
                            } label: {
                                Label(ep.isPlayed ? "标记本集为未看" : "标记本集为已看", systemImage: "checkmark.circle")
                            }
                            Button {
                                coordinator.downloadToOfflineCache(item: item, episode: ep)
                            } label: {
                                Label("离线缓存本集", systemImage: "arrow.down.circle")
                            }
                        }
                    }
                }
            }
        }
    }

    private func seasonDisplayTitle(_ seasonNum: Int) -> String {
        if seasonNum == 0 {
            if let custom = item.seasonDescriptors.first(where: { $0.seasonNumber == 0 })?.title.trimmingCharacters(in: .whitespacesAndNewlines),
               !custom.isEmpty,
               custom != "第 0 季"
            {
                return custom
            }
            return "特别篇"
        }
        return "第 \(seasonNum) 季"
    }

    private func seasonChipButton(_ seasonNum: Int) -> some View {
        let selected = coordinator.selectedDetailSeason == seasonNum
        return Button {
            coordinator.selectSeason(seasonNum)
        } label: {
            Text(seasonDisplayTitle(seasonNum))
                .obsidianFont(size: 12.5, weight: selected ? .bold : .medium, maxScale: 1.2)
                .foregroundStyle(selected ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                .padding(.horizontal, 13)
                .frame(minHeight: 38)
                .background(selected ? Color.white.opacity(0.16) : ObsidianPalette.bgElevated, in: Capsule())
                .overlay(
                    Capsule()
                        .strokeBorder(selected ? Color.white.opacity(0.38) : ObsidianPalette.borderHairline, lineWidth: selected ? 0.9 : 0.7)
                )
                .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)
        }
        .obsidianGlassButton()
        .accessibilityAddTraits(selected ? [.isButton, .isSelected] : [.isButton])
    }
}

// MARK: - Search View & Cmd+K Global Spotlight Command Palette (With Scoped Focus Token Bag!)

public struct CinemaSearchView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    public let isCompactMobile: Bool
    public let topSafeClearance: CGFloat
    public let leadingTitleOffset: CGFloat

    @State private var focusToken = UUID()
    @FocusState private var isSearchFieldFocused: Bool

    public init(
        coordinator: FramaAppCoordinator,
        isCompactMobile: Bool = false,
        topSafeClearance: CGFloat = 0,
        leadingTitleOffset: CGFloat = 0
    ) {
        self.coordinator = coordinator
        self.isCompactMobile = isCompactMobile
        self.topSafeClearance = topSafeClearance
        self.leadingTitleOffset = leadingTitleOffset
    }

    private var availableExplorationGenres: [String] {
        var counts: [String: Int] = [:]
        for item in coordinator.visibleItems {
            for g in item.genres {
                let clean = g.trimmingCharacters(in: .whitespacesAndNewlines)
                if !clean.isEmpty {
                    counts[clean, default: 0] += 1
                }
            }
        }
        let ranked = counts.sorted { lhs, rhs in
            if lhs.value != rhs.value { return lhs.value > rhs.value }
            return lhs.key < rhs.key
        }.map(\.key)
        if ranked.count >= 3 {
            return Array(ranked.prefix(8))
        }
        return ["科幻", "冒险", "悬疑", "纪录", "动画", "家庭"]
    }

    public var body: some View {
        #if os(macOS)
        let showIndicators = true
        #else
        let showIndicators = false
        #endif
        return ScrollView(.vertical, showsIndicators: showIndicators) {
            VStack(alignment: .leading, spacing: 22) {
                Text("搜索")
                    .obsidianFont(size: isCompactMobile ? 30 : 26, weight: .bold, relativeTo: .largeTitle, maxScale: 1.25)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget, alignment: .leading)
                    .padding(.leading, leadingTitleOffset)

                if let err = coordinator.statusErrorMessage, !err.isEmpty, coordinator.requiresReauthenticationServerID != nil {
                    ServerStatusErrorBanner(
                        message: err,
                        isLoading: coordinator.isSearchingRemote,
                        isAuthExpired: true,
                        onRetry: { coordinator.recordSearchCommit(coordinator.searchQuery) },
                        onSwitchRoute: { coordinator.openRouteManagement() },
                        onReauthenticate: { coordinator.openReauthenticationSheet() }
                    )
                }

                // Visible Search Field + iOS Native Cancel Keyboard Dismiss Button (`[A-10, MAC-P1-07]`)
                HStack(spacing: 10) {
                    HStack(spacing: 10) {
                        Image(systemName: "magnifyingglass")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(ObsidianPalette.textMuted)

                        TextField(
                            "",
                            text: $coordinator.searchQuery,
                            prompt: ObsidianPalette.prompt("搜索片名、原名、导演演职员或类型…")
                        )
                            .textFieldStyle(.plain)
                            .focusEffectDisabled()
                            .submitLabel(.search)
                            .obsidianFont(size: 15, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .focused($isSearchFieldFocused)
                            .onSubmit {
                                coordinator.recordSearchCommit(coordinator.searchQuery)
                            }

                        if !coordinator.searchQuery.isEmpty {
                            Button {
                                coordinator.searchQuery = ""
                            } label: {
                                Image(systemName: "xmark.circle.fill")
                                    .font(.system(size: 16))
                                    .foregroundStyle(ObsidianPalette.textSecondary)
                                    .higTouchTarget(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                            .accessibilityLabel("清空搜索词")
                        }
                    }
                    .padding(.leading, 14)
                    .padding(.trailing, 6)
                    .frame(minHeight: 46)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 13, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 13, style: .continuous)
                            .strokeBorder(isSearchFieldFocused ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline, lineWidth: 1)
                    )

                    #if os(iOS)
                    if isSearchFieldFocused {
                        Button("取消") {
                            isSearchFieldFocused = false
                        }
                        .buttonStyle(.plain)
                        .obsidianFont(size: 14, weight: .semibold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .frame(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    #endif
                }
                .onAppear {
                    // Consume pending `⌘F` focus request when transitioning from Home/Library/Detail (`[MAC-B2-P1-02]`)!
                    if coordinator.pendingFocusSearchField {
                        coordinator.pendingFocusSearchField = false
                        DispatchQueue.main.async {
                            isSearchFieldFocused = true
                        }
                    }
                }
                .onChange(of: isSearchFieldFocused) { _, focused in
                    coordinator.setTextFocus(focused, token: focusToken)
                }
                .onChange(of: coordinator.searchFocusRequestCounter) { _, _ in
                    coordinator.pendingFocusSearchField = false
                    isSearchFieldFocused = true
                }

                if coordinator.searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    if !coordinator.recentSearchTerms.isEmpty {
                        VStack(alignment: .leading, spacing: 10) {
                            HStack {
                                Text("最近搜索")
                                    .font(.system(size: 14, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textSecondary)
                                Spacer()
                                Button {
                                    coordinator.clearSearchHistoryForActiveProfile()
                                } label: {
                                    Text("清空记录")
                                        .font(.system(size: 12.5, weight: .medium))
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                        .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)
                                }
                                .obsidianGlassButton()
                            }

                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach(coordinator.recentSearchTerms, id: \.self) { term in
                                        Button {
                                            coordinator.searchQuery = term
                                            coordinator.recordSearchCommit(term)
                                        } label: {
                                            HStack(spacing: 5) {
                                                Image(systemName: "clock.arrow.circlepath")
                                                    .font(.system(size: 11))
                                                Text(term)
                                                    .font(.system(size: 13, weight: .medium))
                                            }
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                            .padding(.horizontal, 14)
                                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                            .background(ObsidianPalette.bgElevated, in: Capsule())
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                        }
                    }

                    VStack(alignment: .leading, spacing: 14) {
                        VStack(alignment: .leading, spacing: 10) {
                            Text("按题材探索")
                                .obsidianFont(size: 14, weight: .semibold, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.textSecondary)

                            // Edge-to-Edge horizontal genre pills without harsh right fade (`[UX-08]`)
                            let searchHInset: CGFloat = isCompactMobile ? 16 : 28
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    ForEach(availableExplorationGenres, id: \.self) { genre in
                                        let isChosen = (coordinator.selectedExplorationGenre == genre)
                                        Button {
                                            isSearchFieldFocused = false
                                            coordinator.selectExplorationGenre(genre)
                                        } label: {
                                            Text(genre)
                                                .obsidianFont(size: 13.5, weight: isChosen ? .bold : .semibold, maxScale: 1.2)
                                                .foregroundStyle(ObsidianPalette.textPrimary)
                                                .padding(.horizontal, 16)
                                                .frame(height: 36)
                                                .background(
                                                    isChosen ? Color.white.opacity(0.16) : ObsidianPalette.bgElevated,
                                                    in: Capsule(style: .circular)
                                                )
                                                .overlay(
                                                    Capsule(style: .circular)
                                                        .strokeBorder(isChosen ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline, lineWidth: isChosen ? 0.95 : 0.7)
                                                )
                                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                                .contentShape(Rectangle())
                                        }
                                        .obsidianGlassButton()
                                        .accessibilityAddTraits(isChosen ? [.isButton, .isSelected] : [.isButton])
                                    }
                                }
                                .padding(.horizontal, searchHInset)
                            }
                            .padding(.horizontal, -searchHInset)
                        }

                        if let chosenGenre = coordinator.selectedExplorationGenre {
                            let genreMatches = coordinator.computedExplorationGenreItems
                            if genreMatches.isEmpty && coordinator.isExploringGenreRemote {
                                HStack(spacing: 10) {
                                    ProgressView().controlSize(.small)
                                    Text("正在媒体库中检索「\(chosenGenre)」题材影片…")
                                        .obsidianFont(size: 13.5, weight: .medium, maxScale: 1.25)
                                        .foregroundStyle(ObsidianPalette.textSecondary)
                                }
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 32)
                            } else if genreMatches.isEmpty {
                                VStack(spacing: 8) {
                                    Text("当前媒体库暂无「\(chosenGenre)」题材影片")
                                        .obsidianFont(size: 14.5, weight: .semibold, maxScale: 1.25)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                    Text("可切换其他题材标签或直接在上方输入片名关键词检索。")
                                        .obsidianFont(size: 12.5, maxScale: 1.25)
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                }
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 28)
                            } else {
                                let minW: CGFloat = isCompactMobile ? 106 : 156
                                let cols = [GridItem(.adaptive(minimum: minW, maximum: minW + 52), spacing: isCompactMobile ? 14 : 18, alignment: .top)]
                                LazyVGrid(columns: cols, alignment: .leading, spacing: 20) {
                                    ForEach(genreMatches) { item in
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
                                    }
                                }
                                .padding(.top, 4)
                            }
                        } else {
                            // Default Empty-State Recommended Catalog Grid (eliminates 55%–80% black void on iPhone/iPad Search `[A-P1-04]`)!
                            let recommended = Array(
                                coordinator.visibleItems
                                    .sorted { lhs, rhs in
                                        if abs(lhs.communityRating - rhs.communityRating) > 0.05 {
                                            return lhs.communityRating > rhs.communityRating
                                        }
                                        return lhs.year > rhs.year
                                    }
                                    .prefix(12)
                            )
                            if !recommended.isEmpty {
                                VStack(alignment: .leading, spacing: 12) {
                                    HStack {
                                        Text(coordinator.isKidsModeActive ? "合家欢精选推荐" : "热门高分推荐")
                                            .obsidianFont(size: 15, weight: .bold, maxScale: 1.2)
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                        Spacer()
                                        Text("共 \(recommended.count) 部")
                                            .obsidianFont(size: 12, maxScale: 1.15)
                                            .foregroundStyle(ObsidianPalette.textMuted)
                                            .monospacedDigit()
                                    }
                                    let minW: CGFloat = isCompactMobile ? 106 : 156
                                    let cols = [GridItem(.adaptive(minimum: minW, maximum: minW + 52), spacing: isCompactMobile ? 14 : 18, alignment: .top)]
                                    LazyVGrid(columns: cols, alignment: .leading, spacing: 20) {
                                        ForEach(recommended) { item in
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
                                        }
                                    }
                                }
                                .padding(.top, 4)
                            }
                        }
                    }
                } else {
                    let results = coordinator.computedSearchResults
                    if results.isEmpty && coordinator.isSearchingRemote {
                        HStack(spacing: 10) {
                            ProgressView().controlSize(.small)
                            Text("正在媒体库中检索「\(coordinator.searchQuery)」…")
                                .font(.system(size: 14, weight: .medium))
                                .foregroundStyle(ObsidianPalette.textSecondary)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 48)
                    } else if results.isEmpty {
                        VStack(spacing: 10) {
                            Image(systemName: "magnifyingglass")
                                .font(.system(size: 30, weight: .light))
                                .foregroundStyle(ObsidianPalette.textMuted)
                            Text("未找到与「\(coordinator.searchQuery)」相关的影片")
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                            Text("请尝试更简短的片名、演职员姓名，或切换题材标签重新查找。")
                                .font(.system(size: 13))
                                .foregroundStyle(ObsidianPalette.textMuted)
                                .multilineTextAlignment(.center)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 48)
                    } else {
                        let minW: CGFloat = isCompactMobile ? 106 : 156
                        let cols = [GridItem(.adaptive(minimum: minW, maximum: minW + 52), spacing: isCompactMobile ? 14 : 18)]
                        LazyVGrid(columns: cols, alignment: .leading, spacing: 20) {
                            ForEach(results) { item in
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
                            }
                        }
                    }
                }

                Spacer(minLength: isCompactMobile ? 108 : 40)
            }
            .padding(.horizontal, isCompactMobile ? 16 : 28)
            .padding(.top, max(isCompactMobile ? 10 : 18, topSafeClearance))
        }
        .scrollDismissesKeyboard(.interactively)
        .background(ObsidianPalette.bgDeep)
        .onDisappear {
            // Unconditionally release this view's focus token on unmount (`[C9-P1-02]`):
            // launching playback straight from an active search field NEVER leaves focus locked!
            coordinator.setTextFocus(false, token: focusToken)
        }
    }
}

public struct SpotlightCommandPaletteView: View {
    private struct PaletteCommandOption: Identifiable {
        let id: String
        let icon: String
        let title: String
        let trailingText: String?
        let action: @MainActor () -> Void
    }

    @ObservedObject public var coordinator: FramaAppCoordinator
    @State private var query: String = ""
    @State private var selectedIndex: Int = 0
    @State private var remoteDebounceTask: Task<Void, Never>?
    @State private var focusToken = UUID()
    @FocusState private var isFocused: Bool

    public init(coordinator: FramaAppCoordinator) {
        self.coordinator = coordinator
    }

    private var matchingItems: [CinemaCatalogItem] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if q.isEmpty {
            return Array(coordinator.visibleItems.prefix(6))
        }
        let lower = q.lowercased()
        var results = coordinator.visibleItems.filter { item in
            item.title.lowercased().contains(lower)
                || (item.originalTitle?.lowercased().contains(lower) ?? false)
                || item.cast.contains(where: { $0.name.lowercased().contains(lower) })
                || item.genres.contains(where: { $0.lowercased().contains(lower) })
        }
        for remote in coordinator.commandPaletteRemoteResults where remote.serverId == coordinator.activeServerID {
            if (!coordinator.isKidsModeActive || remote.isKidsFriendly) && !results.contains(where: { $0.id == remote.id }) {
                results.append(remote)
            }
        }
        return results
    }

    private var matchingServers: [CinemaServerDescriptor] {
        guard !coordinator.isKidsModeActive else { return [] }
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty {
            return coordinator.servers
        }
        return coordinator.servers.filter { srv in
            srv.name.lowercased().contains(q)
                || srv.hostSummary.lowercased().contains(q)
                || ObsidianPalette.serverKindDisplayName(srv.serverKind).lowercased().contains(q)
        }
    }

    private var allNavigableOptions: [PaletteCommandOption] {
        var list: [PaletteCommandOption] = matchingItems.map { item in
            PaletteCommandOption(
                id: "item-\(item.id)",
                icon: item.kind == .movie ? "film" : "play.rectangle.on.rectangle",
                title: item.title,
                trailingText: String(item.year)
            ) {
                coordinator.isPresentingCommandPalette = false
                coordinator.openDetail(for: item)
            }
        }
        for srv in matchingServers {
            let isActive = coordinator.activeServer?.id == srv.id
            list.append(
                PaletteCommandOption(
                    id: "srv-\(srv.id)",
                    icon: "server.rack",
                    title: "切换媒体库：\(srv.name) (\(ObsidianPalette.serverKindDisplayName(srv.serverKind)))",
                    trailingText: isActive ? "当前使用" : srv.hostSummary
                ) {
                    coordinator.isPresentingCommandPalette = false
                    Task { await coordinator.switchServer(to: srv.id) }
                }
            )
        }
        if !coordinator.isKidsModeActive {
            list.append(
                PaletteCommandOption(
                    id: "act-add-server",
                    icon: "plus.circle",
                    title: "连接新的媒体服务器（Emby / Jellyfin / Plex / 飞牛）",
                    trailingText: nil
                ) {
                    coordinator.requestFollowUpModalAfterClosingCommandPalette(.addServer)
                }
            )
            list.append(
                PaletteCommandOption(
                    id: "act-tv-push",
                    icon: "tv.and.mediabox",
                    title: "向客厅电视推送服务器配置 & 备份恢复",
                    trailingText: nil
                ) {
                    coordinator.requestFollowUpModalAfterClosingCommandPalette(.tvPushWizard(scannedPairURL: nil))
                }
            )
        }
        list.append(
            PaletteCommandOption(
                id: "act-kids-mode",
                icon: "figure.and.child.holdinghands",
                title: coordinator.isKidsModeActive ? "家长验证退出儿童模式" : "开启儿童模式（合家欢内容保护）",
                trailingText: nil
            ) {
                coordinator.requestFollowUpModalAfterClosingCommandPalette(
                    coordinator.isKidsModeActive ? .kidsExitPinPrompt : .enterKidsMode
                )
            }
        )
        return list
    }

    public var body: some View {
        let options = allNavigableOptions
        let clampedSelected = options.isEmpty ? 0 : min(max(0, selectedIndex), options.count - 1)

        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 10) {
                Image(systemName: "magnifyingglass")
                    .font(.system(size: 15, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textSecondary)
                #if os(macOS)
                let palettePlaceholder = "快速跳转影片、切换服务器或执行操作（↑↓ 选择，回车直达）…"
                #else
                let palettePlaceholder = "快速跳转影片、切换服务器或执行操作…"
                #endif
                TextField("", text: $query, prompt: ObsidianPalette.prompt(palettePlaceholder))
                    .textFieldStyle(.plain)
                    .focusEffectDisabled()
                    .font(.system(size: 15))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .focused($isFocused)
                    .onSubmit {
                        if !options.isEmpty {
                            options[clampedSelected].action()
                        }
                    }
                Button {
                    coordinator.isPresentingCommandPalette = false
                } label: {
                    Text("关闭")
                        .font(.system(size: 12.5, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
                .keyboardShortcut(.cancelAction)
            }
            .padding(.horizontal, 12)
            .obsidianInputFieldChrome(isFocused: isFocused, cornerRadius: 12, fillColor: ObsidianPalette.bgCard)

            Divider().overlay(ObsidianPalette.borderHairline)

            ScrollView(.vertical, showsIndicators: false) {
                VStack(alignment: .leading, spacing: 8) {
                    if !matchingItems.isEmpty {
                        Text("影片直达")
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textMuted)

                        ForEach(Array(matchingItems.enumerated()), id: \.element.id) { idx, item in
                            let highlighted = clampedSelected == idx
                            Button {
                                coordinator.isPresentingCommandPalette = false
                                coordinator.openDetail(for: item)
                            } label: {
                                HStack(spacing: 10) {
                                    Image(systemName: item.kind == .movie ? "film" : "play.rectangle.on.rectangle")
                                        .foregroundStyle(ObsidianPalette.textSecondary)
                                    Text(item.title)
                                        .font(.system(size: 13.5, weight: highlighted ? .bold : .medium))
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .lineLimit(1)
                                    Spacer()
                                    Text(String(item.year))
                                        .font(.system(size: 12))
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                        .monospacedDigit()
                                }
                                .padding(.horizontal, 12)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(
                                    highlighted ? Color.white.opacity(0.16) : ObsidianPalette.bgSurface.opacity(0.65),
                                    in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                                )
                                .overlay(
                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                        .strokeBorder(highlighted ? Color.white.opacity(0.36) : Color.clear, lineWidth: 0.8)
                                )
                            }
                            .obsidianRowButton(cornerRadius: 10)
                        }
                    }

                    if !matchingServers.isEmpty {
                        Text("切换媒体服务器")
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textMuted)
                            .padding(.top, 6)

                        let baseIdx = matchingItems.count
                        ForEach(Array(matchingServers.enumerated()), id: \.element.id) { sOffset, srv in
                            let optIdx = baseIdx + sOffset
                            let highlighted = clampedSelected == optIdx
                            let isCurrent = coordinator.activeServer?.id == srv.id
                            Button {
                                coordinator.isPresentingCommandPalette = false
                                Task { await coordinator.switchServer(to: srv.id) }
                            } label: {
                                HStack(spacing: 10) {
                                    Circle()
                                        .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                        .frame(width: 8, height: 8)
                                    Text("\(srv.name) · \(ObsidianPalette.serverKindDisplayName(srv.serverKind))")
                                        .font(.system(size: 13.5, weight: highlighted ? .bold : .medium))
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .lineLimit(1)
                                    Spacer()
                                    if isCurrent {
                                        Text("当前使用")
                                            .font(.system(size: 11.5, weight: .medium))
                                            .foregroundStyle(ObsidianPalette.watchedMint)
                                            .lineLimit(1)
                                    } else {
                                        Text(srv.hostSummary)
                                            .font(.system(size: 11.5, design: .monospaced))
                                            .foregroundStyle(ObsidianPalette.textMuted)
                                            .lineLimit(1)
                                    }
                                }
                                .padding(.horizontal, 12)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(
                                    highlighted ? Color.white.opacity(0.16) : ObsidianPalette.bgCard,
                                    in: RoundedRectangle(cornerRadius: 10, style: .continuous)
                                )
                                .overlay(
                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                        .strokeBorder(highlighted ? Color.white.opacity(0.36) : Color.clear, lineWidth: 0.8)
                                )
                            }
                            .obsidianRowButton(cornerRadius: 10)
                        }
                    }

                    Text("快捷操作")
                        .font(.system(size: 11.5, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textMuted)
                        .padding(.top, 6)

                    let actionBaseIdx = matchingItems.count + matchingServers.count
                    ForEach(Array(options.dropFirst(actionBaseIdx).enumerated()), id: \.element.id) { aOffset, opt in
                        let highlighted = clampedSelected == (actionBaseIdx + aOffset)
                        paletteActionRow(icon: opt.icon, title: opt.title, highlighted: highlighted) {
                            opt.action()
                        }
                    }
                }
            }
            .frame(maxHeight: 350)
        }
        .frame(maxWidth: 536)
        .padding(18)
        .background(ObsidianPalette.bgElevated)
        .onKeyPress(.downArrow) {
            guard !options.isEmpty else { return .ignored }
            selectedIndex = (clampedSelected + 1) % options.count
            return .handled
        }
        .onKeyPress(.upArrow) {
            guard !options.isEmpty else { return .ignored }
            selectedIndex = (clampedSelected - 1 + options.count) % options.count
            return .handled
        }
        .onKeyPress(.escape) {
            coordinator.isPresentingCommandPalette = false
            return .handled
        }
        .onChange(of: query) { _, newValue in
            selectedIndex = 0
            remoteDebounceTask?.cancel()
            let trimmed = newValue.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else {
                coordinator.searchForCommandPalette("")
                return
            }
            remoteDebounceTask = Task { @MainActor in
                try? await Task.sleep(nanoseconds: 240_000_000)
                guard !Task.isCancelled else { return }
                coordinator.searchForCommandPalette(trimmed)
            }
        }
        .onAppear {
            isFocused = true
            coordinator.setTextFocus(true, token: focusToken)
        }
        .onDisappear {
            remoteDebounceTask?.cancel()
            coordinator.setTextFocus(false, token: focusToken)
        }
    }

    private func paletteActionRow(icon: String, title: String, highlighted: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 10) {
                Image(systemName: icon)
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .frame(width: 22)
                Text(title)
                    .font(.system(size: 13.5, weight: highlighted ? .bold : .medium))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                Spacer()
            }
            .padding(.horizontal, 12)
            .frame(minHeight: ObsidianMetrics.minTouchTarget)
            .background(
                highlighted ? Color.white.opacity(0.16) : ObsidianPalette.bgCard,
                in: RoundedRectangle(cornerRadius: 10, style: .continuous)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .strokeBorder(highlighted ? Color.white.opacity(0.36) : Color.clear, lineWidth: 0.8)
            )
        }
        .obsidianRowButton(cornerRadius: 10)
    }
}

// MARK: - Native Person Filmography Sheet (Preserves Underlying Detail Screen & Back-Stack `[R11-A-P1-05]`)

public struct PersonFilmographySheetView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    public let member: CinemaCastMember
    @Environment(\.dismiss) private var dismiss

    public init(coordinator: FramaAppCoordinator, member: CinemaCastMember) {
        self.coordinator = coordinator
        self.member = member
    }

    public var body: some View {
        let works = coordinator.personFilmographyItems(for: member)
        let columns = [GridItem(.adaptive(minimum: 128, maximum: 168), spacing: 14, alignment: .top)]
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 12) {
                if let avatarURL = member.imageUrl, !avatarURL.isEmpty {
                    FramaArtworkView(
                        artworkSource: avatarURL,
                        role: .poster,
                        authContext: coordinator.activeAuthContext,
                        expectedServerID: coordinator.activeServerID,
                        fallbackTitle: String(member.name.prefix(1))
                    )
                    .frame(width: 44, height: 44)
                    .clipShape(Circle())
                } else {
                    Circle()
                        .fill(ObsidianPalette.bgSurface)
                        .frame(width: 44, height: 44)
                        .overlay(
                            Text(String(member.name.prefix(1)))
                                .font(.system(size: 16, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                        )
                }

                VStack(alignment: .leading, spacing: 2) {
                    Text(member.name)
                        .obsidianFont(size: 18, weight: .bold, maxScale: 1.25)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .lineLimit(1)
                    Text(member.roleName.isEmpty ? "演职员作品集" : "\(member.roleName) · 共 \(works.count) 部相关作品")
                        .obsidianFont(size: 12.5, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .monospacedDigit()
                        .lineLimit(1)
                }

                Spacer()

                Button {
                    dismiss()
                } label: {
                    Text("完成")
                        .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 14)
                        .frame(minHeight: 34)
                        .background(ObsidianPalette.bgSurface, in: Capsule())
                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.75))
                        .higTouchTarget(minWidth: 60, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
                .keyboardShortcut(.cancelAction)
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 14)

            Divider().overlay(ObsidianPalette.borderHairline)

            ScrollView(.vertical, showsIndicators: false) {
                if coordinator.isLoadingPersonFilmography && works.isEmpty {
                    ObsidianPosterGridSkeletonView(isCompactMobile: true)
                        .padding(20)
                } else if works.isEmpty {
                    VStack(spacing: 10) {
                        Image(systemName: "film.stack")
                            .font(.system(size: 32, weight: .light))
                            .foregroundStyle(ObsidianPalette.textMuted)
                        Text("当前媒体库暂无该影人的其他作品")
                            .obsidianFont(size: 14, weight: .medium, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 64)
                } else {
                    LazyVGrid(columns: columns, alignment: .leading, spacing: 18) {
                        ForEach(works) { item in
                            CinemaPosterCard(
                                item: item,
                                authContext: coordinator.activeAuthContext,
                                isDownloaded: coordinator.offlineManager.isDownloaded(
                                    serverId: item.serverId,
                                    itemId: item.id,
                                    profileId: coordinator.activeProfileID,
                                    isKidsMode: coordinator.isKidsModeActive
                                ),
                                compactMobileTitle: true,
                                onOpenDetail: {
                                    coordinator.dismissPersonFilmography()
                                    coordinator.openDetail(for: item)
                                },
                                onQuickPlay: {
                                    coordinator.dismissPersonFilmography()
                                    Task { await coordinator.startPlayback(item: item) }
                                },
                                onToggleFavorite: { coordinator.toggleFavorite(itemID: item.id) },
                                onToggleWatched: { coordinator.toggleWatched(itemID: item.id) },
                                onDownload: { coordinator.downloadToOfflineCache(item: item) }
                            )
                        }
                    }
                    .padding(20)
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 540, idealWidth: 640, maxWidth: 740, minHeight: 420, idealHeight: 540, maxHeight: 680)
        #endif
        .background(ObsidianPalette.bgElevated.ignoresSafeArea())
        .preferredColorScheme(.dark)
    }
}
