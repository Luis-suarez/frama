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
        ZStack(alignment: .top) {
            ScrollView(.vertical, showsIndicators: false) {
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

                        LinearGradient(
                            stops: [
                                .init(color: Color.black.opacity(0.42), location: 0.0),
                                .init(color: Color.clear, location: 0.30),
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

                VStack(alignment: .leading, spacing: 24) {
                    // 3-Column Technical Spec Plaque
                    if let src = activeSource {
                        technicalSpecPlaque(source: src)
                    }

                    // Multi-version media source selector
                    if item.sources.count > 1 {
                        VStack(alignment: .leading, spacing: 10) {
                            Text("版本与清晰度")
                                .font(.system(size: 15, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)

                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 10) {
                                    ForEach(item.sources) { src in
                                        let isSelected = src.id == (coordinator.selectedDetailSourceID ?? item.sources.first?.id)
                                        Button {
                                            coordinator.selectedDetailSourceID = src.id
                                        } label: {
                                            VStack(alignment: .leading, spacing: 3) {
                                                HStack(spacing: 6) {
                                                    if isSelected {
                                                        Image(systemName: "checkmark.circle.fill")
                                                            .font(.system(size: 12, weight: .bold))
                                                            .foregroundStyle(ObsidianPalette.watchedMint)
                                                    }
                                                    Text(src.label)
                                                        .font(.system(size: 13, weight: .semibold))
                                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                                }
                                                let ratePart = src.bitrateMbps > 0.05 ? " · \(String(format: "%.1f Mbps", src.bitrateMbps))" : ""
                                                Text("\(src.container)\(ratePart) · \(src.fileSizeText)")
                                                    .font(.system(size: 11.5))
                                                    .foregroundStyle(ObsidianPalette.textSecondary)
                                                    .monospacedDigit()
                                            }
                                            .padding(.horizontal, 14)
                                            .padding(.vertical, 9)
                                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                            .background(
                                                isSelected ? Color.white.opacity(0.14) : ObsidianPalette.bgElevated,
                                                in: RoundedRectangle(cornerRadius: 12, style: .continuous)
                                            )
                                            .overlay(
                                                RoundedRectangle(cornerRadius: 12, style: .continuous)
                                                    .strokeBorder(
                                                        isSelected ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline,
                                                        lineWidth: isSelected ? 1.1 : 0.8
                                                    )
                                            )
                                        }
                                        .obsidianGlassButton()
                                        .accessibilityAddTraits(isSelected ? [.isButton, .isSelected] : [.isButton])
                                    }
                                }
                            }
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
                            .frame(maxWidth: 620, alignment: .leading)
                    }

                    // Multi-Season Segmented Picker & Episode Still List
                    if item.kind == .series && (!item.seasons.isEmpty || !item.seasonDescriptors.isEmpty) {
                        seasonAndEpisodeSection
                    }

                    // Cast & Crew Filmography Links (connected to real Rust `personItems`!)
                    if !item.cast.isEmpty {
                        VStack(alignment: .leading, spacing: 12) {
                            Text("主创与演职员")
                                .font(.system(size: 15, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)

                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 12) {
                                    ForEach(item.cast) { member in
                                        Button {
                                            coordinator.filterByCastMember(member)
                                        } label: {
                                            HStack(spacing: 10) {
                                                Circle()
                                                    .fill(ObsidianPalette.bgSurface)
                                                    .frame(width: 34, height: 34)
                                                    .overlay(
                                                        Text(String(member.name.prefix(1)))
                                                            .font(.system(size: 13, weight: .bold))
                                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                                    )
                                                VStack(alignment: .leading, spacing: 2) {
                                                    Text(member.name)
                                                        .font(.system(size: 13, weight: .semibold))
                                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                                    Text(member.roleName)
                                                        .font(.system(size: 11.5))
                                                        .foregroundStyle(ObsidianPalette.textMuted)
                                                }
                                            }
                                            .padding(.horizontal, 12)
                                            .padding(.vertical, 8)
                                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                            .background(ObsidianPalette.bgElevated, in: Capsule())
                                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                        }
                    }

                    Spacer(minLength: isCompactMobile ? 104 : 44)
                }
                .padding(.horizontal, isCompactMobile ? 16 : 28)
                }
            }
            .coordinateSpace(name: "detailScrollSpace")
            .onPreferenceChange(DetailScrollOffsetKey.self) { offset in
                scrolledDownDistance = offset
            }

            // Pinned Sticky Frosted Top Navigation Row on iOS/iPadOS (`[B9-P1-05]`):
            // NEVER scrolls away, and smoothly reveals frosted glass + title when scrolled past hero!
            if showsInlineTopBackBar {
                let showStickyGlass = scrolledDownDistance > 118
                let safeTopPad = max(isCompactMobile ? 48 : 18, topSafeClearance)
                HStack(spacing: 10) {
                    Button {
                        coordinator.activeDetailItemID = nil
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
            coordinator.activeDetailItemID = nil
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
                    let detailRatingSuffix = item.communityRating > 0.05 ? " · ★ \(String(format: "%.1f", item.communityRating))" : ""
                    Text("\(String(item.year)) · \(item.contentRating) · \(item.runtimeText)\(detailRatingSuffix)")
                        .font(.system(size: 12.5, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.96))
                        .monospacedDigit()
                        .lineLimit(1)
                        .padding(.horizontal, 9)
                        .padding(.vertical, 3)
                        .background(
                            Color(red: 8 / 255.0, green: 8 / 255.0, blue: 14 / 255.0).opacity(0.46),
                            in: Capsule()
                        )
                        .cinemaDualTextShadow()
                }

                // Balanced 2-line limit handles ultra-long CJK + English archival titles cleanly
                Text(item.title)
                    .obsidianFont(size: isCompactMobile ? 22 : 30, weight: .bold, relativeTo: .title, maxScale: 1.25)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .lineLimit(2)
                    .frame(maxWidth: 740, alignment: .leading)
                    .cinemaDualTextShadow(intensity: 1.1)

                if let orig = item.originalTitle, !orig.isEmpty {
                    Text(orig)
                        .obsidianFont(size: 13, weight: .medium, relativeTo: .subheadline, maxScale: 1.25)
                        .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.86))
                        .lineLimit(2)
                        .cinemaDualTextShadow(intensity: 1.18)
                }

                // Action Row: 1 Pure-White Primary Play CTA + Quiet Glass Secondary Actions (all >= 44x44pt)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) {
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

                        let targetRestartEp = (item.kind == .series) ? coordinator.preferredResumeEpisode(for: item) : nil
                        let hasInProgressResume = (targetRestartEp != nil)
                            ? ((targetRestartEp!.watchedSec > 30) && !targetRestartEp!.isPlayed)
                            : (item.resumePositionSec > 30 && !item.isWatched)
                        if hasInProgressResume {
                            let restartTitle = targetRestartEp.map { "从头播放 \($0.codeLabel)" } ?? "从头播放"
                            Button {
                                Task { await coordinator.startPlayback(item: item, episode: targetRestartEp, restartFromZero: true) }
                            } label: {
                                Label(restartTitle, systemImage: "gobackward")
                                    .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .padding(.horizontal, 14)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.bgElevated, in: Capsule())
                                    .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                            }
                            .obsidianGlassButton()
                        }

                        Button {
                            coordinator.toggleFavorite(itemID: item.id)
                        } label: {
                            Label(item.isFavorite ? "已收藏" : "收藏", systemImage: item.isFavorite ? "heart.fill" : "heart")
                                .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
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
                        .obsidianGlassButton()

                        Button {
                            coordinator.toggleWatched(itemID: item.id)
                        } label: {
                            Label(item.isWatched ? "已看" : "标为已看", systemImage: item.isWatched ? "checkmark.circle.fill" : "checkmark.circle")
                                .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                .foregroundStyle(item.isWatched ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                                .padding(.horizontal, 14)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.bgElevated, in: Capsule())
                                .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                        }
                        .obsidianGlassButton()

                        let downloaded = coordinator.offlineManager.isDownloaded(
                            serverId: item.serverId,
                            itemId: item.id,
                            profileId: coordinator.activeProfileID,
                            isKidsMode: coordinator.isKidsModeActive
                        )
                        if item.kind == .series && !(item.seasons[coordinator.selectedDetailSeason] ?? []).isEmpty {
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
                                Image(systemName: downloaded ? "arrow.down.circle.fill" : "arrow.down.circle")
                                    .font(.system(size: 16, weight: .semibold))
                                    .foregroundStyle(downloaded ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.bgElevated, in: Circle())
                                    .overlay(Circle().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                            }
                            .buttonStyle(.plain)
                            .help("缓存当前剧集或整季到本地")
                            .accessibilityLabel("缓存剧集菜单")
                        } else {
                            Button {
                                coordinator.downloadToOfflineCache(item: item)
                            } label: {
                                Image(systemName: downloaded ? "arrow.down.circle.fill" : "arrow.down.circle")
                                    .font(.system(size: 16, weight: .semibold))
                                    .foregroundStyle(downloaded ? ObsidianPalette.watchedMint : ObsidianPalette.textPrimary)
                                    .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.bgElevated, in: Circle())
                                    .overlay(Circle().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                            }
                            .buttonStyle(.plain)
                            .help(downloaded ? "已离线缓存" : "缓存影片到本地")
                            .accessibilityLabel(downloaded ? "已离线缓存" : "缓存影片到本地")
                        }
                    }
                }
                .padding(.top, 4)
            }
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
            ? "\(source.videoCodec) · \(String(format: "%.1f Mbps", source.bitrateMbps)) (\(source.fileSizeText))"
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
            VStack(spacing: 8) {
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
                    icon: "internaldrive",
                    label: "视频编码与规格",
                    value: bitrateInfo
                )
            }
        } else {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) {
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
                        icon: "internaldrive",
                        label: "视频编码与规格",
                        value: bitrateInfo
                    )
                }
                VStack(spacing: 8) {
                    HStack(spacing: 12) {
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
                    }
                    specCell(
                        icon: "internaldrive",
                        label: "视频编码与规格",
                        value: bitrateInfo
                    )
                }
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
        .frame(maxWidth: .infinity)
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

                if item.sortedSeasonNumbers.count <= 6 {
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
                        Button("重试") {
                            coordinator.selectSeason(coordinator.selectedDetailSeason, forceReload: true)
                        }
                        .obsidianGlassButton()
                        .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 12)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.bgElevated, in: Capsule())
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
                            Button("重新读取") {
                                coordinator.selectSeason(coordinator.selectedDetailSeason, forceReload: true)
                            }
                            .obsidianGlassButton()
                            .obsidianFont(size: 12, weight: .semibold, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 12)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgElevated, in: Capsule())
                        }
                    }
                    .padding(.vertical, 12)
                }
            } else {
                LazyVStack(spacing: 10) {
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
                                        .frame(width: isCompactMobile ? 116 : 152, height: isCompactMobile ? 66 : 86)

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
                                    .frame(width: isCompactMobile ? 116 : 152, height: isCompactMobile ? 66 : 86)
                                    .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 9, style: .continuous)
                                            .strokeBorder(Color.white.opacity(0.14), lineWidth: 0.75)
                                    )

                                    VStack(alignment: .leading, spacing: 4) {
                                        HStack(spacing: 8) {
                                            Text(ep.codeLabel)
                                                .obsidianFont(size: 12, weight: .bold, design: .monospaced, maxScale: 1.2)
                                                .foregroundStyle(ObsidianPalette.textSecondary)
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
                            .buttonStyle(.plain)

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
                            }
                        }
                        .buttonStyle(.plain)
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
        }
        .obsidianGlassButton()
        .higTouchTarget(minWidth: 56, minHeight: ObsidianMetrics.minTouchTarget)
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
        ScrollView(.vertical, showsIndicators: false) {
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

                // Visible Search Field (syncs focus state to block single-key player shortcut misfires!)
                HStack(spacing: 10) {
                    Image(systemName: "magnifyingglass")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(ObsidianPalette.textMuted)

                    TextField("搜索片名、原名、导演演职员或类型…", text: $coordinator.searchQuery)
                        .textFieldStyle(.plain)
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
                        }
                        .buttonStyle(.plain)
                        .higTouchTarget(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget)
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
                .onChange(of: isSearchFieldFocused) { _, focused in
                    coordinator.setTextFocus(focused, token: focusToken)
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
                                }
                                .buttonStyle(.plain)
                                .higTouchTarget(minWidth: 64, minHeight: ObsidianMetrics.minTouchTarget)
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

                    VStack(alignment: .leading, spacing: 10) {
                        Text("按题材探索")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textSecondary)

                        let genreCols = [GridItem(.adaptive(minimum: 110, maximum: 180), spacing: 10)]
                        LazyVGrid(columns: genreCols, spacing: 10) {
                            ForEach(availableExplorationGenres, id: \.self) { genre in
                                let isChosen = (coordinator.selectedExplorationGenre == genre)
                                Button {
                                    coordinator.selectExplorationGenre(genre)
                                } label: {
                                    Text(genre)
                                        .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .frame(maxWidth: .infinity)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(
                                            isChosen ? Color.white.opacity(0.16) : ObsidianPalette.bgElevated,
                                            in: RoundedRectangle(cornerRadius: 12, style: .continuous)
                                        )
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                                .strokeBorder(isChosen ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline, lineWidth: isChosen ? 0.95 : 0.7)
                                        )
                                }
                                .obsidianGlassButton()
                                .accessibilityAddTraits(isChosen ? [.isButton, .isSelected] : [.isButton])
                            }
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
                                let minW: CGFloat = isCompactMobile ? 110 : 156
                                let cols = [GridItem(.adaptive(minimum: minW, maximum: minW + 52), spacing: isCompactMobile ? 12 : 18)]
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
                                            onOpenDetail: { coordinator.openDetail(for: item) },
                                            onQuickPlay: { Task { await coordinator.startPlayback(item: item) } },
                                            onToggleFavorite: { coordinator.toggleFavorite(itemID: item.id) },
                                            onToggleWatched: { coordinator.toggleWatched(itemID: item.id) },
                                            onDownload: { coordinator.downloadToOfflineCache(item: item) }
                                        )
                                    }
                                }
                                .padding(.top, 10)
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
                        let minW: CGFloat = isCompactMobile ? 110 : 156
                        let cols = [GridItem(.adaptive(minimum: minW, maximum: minW + 52), spacing: isCompactMobile ? 12 : 18)]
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
                    coordinator.isPresentingCommandPalette = false
                    coordinator.isPresentingAddServer = true
                }
            )
            list.append(
                PaletteCommandOption(
                    id: "act-tv-push",
                    icon: "tv.and.mediabox",
                    title: "向客厅电视推送服务器配置 & 备份恢复",
                    trailingText: nil
                ) {
                    coordinator.isPresentingCommandPalette = false
                    coordinator.isPresentingTvPushWizard = true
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
                coordinator.isPresentingCommandPalette = false
                if coordinator.isKidsModeActive {
                    coordinator.requestExitKidsModeWithParentalGate()
                } else {
                    Task { await coordinator.requestEnterKidsMode() }
                }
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
                TextField("快速跳转影片、切换服务器或执行操作（↑↓ 选择，回车直达）…", text: $query)
                    .textFieldStyle(.plain)
                    .font(.system(size: 15))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .focused($isFocused)
                    .onSubmit {
                        if !options.isEmpty {
                            options[clampedSelected].action()
                        }
                    }
                Button("关闭") {
                    coordinator.isPresentingCommandPalette = false
                }
                .buttonStyle(.plain)
                .font(.system(size: 12.5, weight: .semibold))
                .foregroundStyle(ObsidianPalette.textSecondary)
                .higTouchTarget(minWidth: 48, minHeight: ObsidianMetrics.minTouchTarget)
            }
            .padding(.horizontal, 12)
            .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 12, style: .continuous))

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
                            .buttonStyle(.plain)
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
                                    Text(isCurrent ? "当前使用" : srv.hostSummary)
                                        .font(.system(size: 11.5, design: .monospaced))
                                        .foregroundStyle(isCurrent ? ObsidianPalette.watchedMint : ObsidianPalette.textMuted)
                                        .lineLimit(1)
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
                            .buttonStyle(.plain)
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
        .buttonStyle(.plain)
    }
}
