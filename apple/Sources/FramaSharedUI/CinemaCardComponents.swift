import Foundation
import FramaCoreKit
import SwiftUI

// MARK: - Subtractive 2:3 Cinema Poster Card (Zero Nested Interactive Regions, HIG >= 44pt)

public struct CinemaPosterCard: View {
    public let item: CinemaCatalogItem
    public let authContext: ServerAuthContext?
    public let isDownloaded: Bool
    public let compactMobileTitle: Bool
    public let onOpenDetail: () -> Void
    public let onQuickPlay: () -> Void
    public let onToggleFavorite: () -> Void
    public let onToggleWatched: () -> Void
    public let onDownload: () -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var isHovered = false

    public init(
        item: CinemaCatalogItem,
        authContext: ServerAuthContext? = nil,
        isDownloaded: Bool = false,
        compactMobileTitle: Bool = false,
        onOpenDetail: @escaping () -> Void,
        onQuickPlay: @escaping () -> Void,
        onToggleFavorite: @escaping () -> Void,
        onToggleWatched: @escaping () -> Void,
        onDownload: @escaping () -> Void
    ) {
        self.item = item
        self.authContext = authContext
        self.isDownloaded = isDownloaded
        self.compactMobileTitle = compactMobileTitle
        self.onOpenDetail = onOpenDetail
        self.onQuickPlay = onQuickPlay
        self.onToggleFavorite = onToggleFavorite
        self.onToggleWatched = onToggleWatched
        self.onDownload = onDownload
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ZStack(alignment: .bottomTrailing) {
                // Primary card surface triggers detail navigation (single non-nested button)
                Button(action: onOpenDetail) {
                    ZStack {
                        FramaArtworkView(
                            artworkSource: item.posterArtwork,
                            role: .poster,
                            authContext: authContext,
                            expectedServerID: item.serverId,
                            fallbackTitle: item.title
                        )
                        // Strict `.fit` container locks uniform 2:3 height across 1-line & 2-line title siblings (`[R12-A-P1-01]`)!
                        .aspectRatio(2.0 / 3.0, contentMode: .fit)

                        // Top badges: max ONE format badge on top-left (translucent dark obsidian + crisp white),
                        // optional watched mint checkmark on top-right — locked to DESIGN_SYSTEM.md
                        VStack {
                            HStack(spacing: 6) {
                                if let hdr = item.hdrBadge {
                                    Text(hdr)
                                        .font(.system(size: 10, weight: .bold, design: .rounded))
                                        .tracking(0.3)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .padding(.horizontal, 6.5)
                                        .padding(.vertical, 3)
                                        .background(
                                            Color(red: 10 / 255.0, green: 10 / 255.0, blue: 14 / 255.0).opacity(0.82),
                                            in: RoundedRectangle(cornerRadius: 5, style: .continuous)
                                        )
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 5, style: .continuous)
                                                .strokeBorder(Color.white.opacity(0.18), lineWidth: 0.6)
                                        )
                                }
                                Spacer(minLength: 4)
                                if item.isWatched {
                                    ZStack {
                                        Circle()
                                            .fill(Color(red: 10 / 255.0, green: 10 / 255.0, blue: 14 / 255.0).opacity(0.82))
                                            .frame(width: 19, height: 19)
                                        Image(systemName: "checkmark")
                                            .font(.system(size: 9.5, weight: .bold))
                                            .foregroundStyle(ObsidianPalette.watchedMint)
                                    }
                                    .overlay(Circle().strokeBorder(Color.white.opacity(0.14), lineWidth: 0.5))
                                } else if isDownloaded {
                                    ZStack {
                                        Circle()
                                            .fill(Color(red: 10 / 255.0, green: 10 / 255.0, blue: 14 / 255.0).opacity(0.82))
                                            .frame(width: 19, height: 19)
                                        Image(systemName: "arrow.down")
                                            .font(.system(size: 9.5, weight: .bold))
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                    }
                                    .overlay(Circle().strokeBorder(Color.white.opacity(0.14), lineWidth: 0.5))
                                }
                            }
                            .padding(8)

                            Spacer()

                            // Subtractive bottom progress hairline (only when mid-progress)
                            if item.progressFraction > 0.01 && !item.isWatched {
                                GeometryReader { barGeo in
                                    ZStack(alignment: .leading) {
                                        Rectangle()
                                            .fill(Color.black.opacity(0.58))
                                        Rectangle()
                                            .fill(ObsidianPalette.accentGold)
                                            .frame(width: max(6, barGeo.size.width * item.progressFraction))
                                    }
                                }
                                .frame(height: 3.5)
                            }
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: ObsidianMetrics.posterCornerRadius, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: ObsidianMetrics.posterCornerRadius, style: .continuous)
                            .strokeBorder(
                                isHovered ? Color.white.opacity(0.38) : ObsidianPalette.borderHairline,
                                lineWidth: isHovered ? 1.1 : 0.7
                            )
                    )
                    .shadow(color: Color.black.opacity(isHovered ? 0.48 : 0.26), radius: isHovered ? 14 : 7, x: 0, y: 5)
                }
                .buttonStyle(ObsidianCardFocusButtonStyle(cornerRadius: ObsidianMetrics.posterCornerRadius))
                .accessibilityLabel(
                    item.communityRating > 0.05
                        ? "\(item.title)，\(String(item.year)) 年，评分 \(String(format: "%.1f", item.communityRating))"
                        : "\(item.title)，\(String(item.year)) 年"
                )
                .accessibilityHint("轻点查看影片详情")

                // Sibling (non-nested!) quick-play button on macOS hover with guaranteed >= 44x44pt hit target
                #if os(macOS)
                if isHovered {
                    Button(action: onQuickPlay) {
                        Image(systemName: "play.fill")
                            .font(.system(size: 13, weight: .bold))
                            .offset(x: 1.0)
                            .foregroundStyle(ObsidianPalette.ctaText)
                            .frame(width: 34, height: 34)
                            .background(ObsidianPalette.ctaFill, in: Circle())
                            .shadow(color: Color.black.opacity(0.5), radius: 8, x: 0, y: 3)
                            .higTouchTarget()
                    }
                    .obsidianPrimaryCTAButton()
                    .padding(4)
                    .help("立即播放 \(item.title)")
                    .accessibilityLabel("立即播放 \(item.title)")
                }
                #endif
            }
            .scaleEffect((isHovered && !reduceMotion) ? 1.02 : 1.0)
            .animation(reduceMotion ? nil : .spring(response: 0.26, dampingFraction: 0.84), value: isHovered)
            .onHover { hovering in
                isHovered = hovering
            }

            // Clean up to 2-line title so 9-16 char CJK & English archival titles never truncate at 8 chars (`[R11-A-P2-02]`)
            VStack(alignment: .leading, spacing: 3) {
                Text(item.title)
                    .obsidianFont(size: compactMobileTitle ? 12.5 : 13.5, weight: .semibold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .multilineTextAlignment(.leading)
                    .lineLimit(2)
                    .truncationMode(.tail)
                    .padding(.trailing, compactMobileTitle ? 2 : 0)

                HStack(spacing: 6) {
                    Text(String(item.year))
                        .obsidianFont(size: 12, weight: .regular, maxScale: 1.18)
                        .foregroundStyle(ObsidianPalette.textMuted)
                        .monospacedDigit()

                    if item.communityRating > 0.05 {
                        Text("·")
                            .obsidianFont(size: 12, maxScale: 1.18)
                            .foregroundStyle(ObsidianPalette.textMuted)

                        HStack(spacing: 2.5) {
                            Image(systemName: "star.fill")
                                .font(.system(size: 9.5))
                                .foregroundStyle(ObsidianPalette.accentGold)
                            Text(String(format: "%.1f", item.communityRating))
                                .obsidianFont(size: 12, weight: .medium, maxScale: 1.18)
                                .foregroundStyle(ObsidianPalette.textSecondary)
                                .monospacedDigit()
                        }
                    }

                    if item.isFavorite {
                        Spacer(minLength: 2)
                        Image(systemName: "heart.fill")
                            .font(.system(size: 10))
                            .foregroundStyle(ObsidianPalette.favoriteRose)
                    }
                }
            }
            // Spoken once by the primary cover Button above — prevent duplicate VoiceOver announcements (`[CD-P2-05]`)!
            .accessibilityHidden(true)
        }
        .contextMenu {
            Button {
                onQuickPlay()
            } label: {
                Label(item.resumePositionSec > 30 && !item.isWatched ? "继续播放" : "立即播放", systemImage: "play.fill")
            }

            Button {
                onOpenDetail()
            } label: {
                Label("查看影片详情", systemImage: "info.circle")
            }

            Divider()

            Button {
                onToggleFavorite()
            } label: {
                Label(
                    item.isFavorite ? "取消收藏" : "加入收藏",
                    systemImage: item.isFavorite ? "heart.slash" : "heart"
                )
            }

            Button {
                onToggleWatched()
            } label: {
                Label(
                    item.isWatched ? "标记为未看" : "标记为已看",
                    systemImage: item.isWatched ? "arrow.uturn.backward.circle" : "checkmark.circle"
                )
            }

            Button {
                onDownload()
            } label: {
                Label(isDownloaded ? "查看 / 管理离线缓存" : "离线缓存到本地", systemImage: isDownloaded ? "checkmark.arrow.trianglehead.counterclockwise" : "arrow.down.circle")
            }

            #if os(macOS)
            Divider()
            Button {
                let spec: String = item.sources.first.map { source in
                    [source.resolutionBadge, source.dynamicRangeBadge, source.audioSummary]
                        .compactMap { part -> String? in
                            guard let part, !part.isEmpty else { return nil }
                            return part
                        }
                        .joined(separator: " · ")
                } ?? item.genres.joined(separator: " / ")
                let summary = "\(item.title) (\(item.year)) — \(spec)"
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(summary, forType: .string)
            } label: {
                Label("拷贝媒体信息", systemImage: "doc.on.doc")
            }
            #endif
        }
    }
}

// MARK: - 16:9 Continue Watching Landscape Card (Split Non-Nested Resume Surface + Detail Caption Bar)

public struct ContinueWatchingCard: View {
    public let item: CinemaCatalogItem
    public let authContext: ServerAuthContext?
    public let cardWidth: CGFloat
    public let onResumePlay: () -> Void
    public let onOpenDetail: () -> Void
    public let onRestartFromBeginning: () -> Void
    public let onMarkWatched: () -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var isHovered = false

    public init(
        item: CinemaCatalogItem,
        authContext: ServerAuthContext? = nil,
        cardWidth: CGFloat = 276,
        onResumePlay: @escaping () -> Void,
        onOpenDetail: @escaping () -> Void,
        onRestartFromBeginning: @escaping () -> Void,
        onMarkWatched: @escaping () -> Void
    ) {
        self.item = item
        self.authContext = authContext
        self.cardWidth = cardWidth
        self.onResumePlay = onResumePlay
        self.onOpenDetail = onOpenDetail
        self.onRestartFromBeginning = onRestartFromBeginning
        self.onMarkWatched = onMarkWatched
    }

    private var cardHeight: CGFloat {
        round(cardWidth * 9.0 / 16.0)
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            // Top 16:9 Artwork Button -> Direct 1-tap Resume Playback
            Button(action: onResumePlay) {
                ZStack(alignment: .bottomLeading) {
                    FramaArtworkView(
                        artworkSource: item.backdropArtwork ?? item.posterArtwork,
                        role: .backdrop,
                        authContext: authContext,
                        expectedServerID: item.serverId,
                        fallbackTitle: item.title
                    )
                    .frame(width: cardWidth, height: cardHeight)

                    // Subtle top edge vignette softens pure white snowframes against Obsidian black (`[B-P3-02]`)
                    LinearGradient(
                        colors: [Color.black.opacity(0.16), Color.clear],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .frame(height: 20)
                    .frame(maxHeight: .infinity, alignment: .top)
                    .allowsHitTesting(false)

                    LinearGradient(
                        stops: [
                            .init(color: Color.clear, location: 0.0),
                            .init(color: Color(red: 7 / 255.0, green: 7 / 255.0, blue: 10 / 255.0).opacity(0.35), location: 0.35),
                            .init(color: Color(red: 7 / 255.0, green: 7 / 255.0, blue: 10 / 255.0).opacity(0.74), location: 0.72),
                            .init(color: Color(red: 7 / 255.0, green: 7 / 255.0, blue: 10 / 255.0).opacity(0.88), location: 1.0),
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .frame(height: 96)
                    .frame(maxHeight: .infinity, alignment: .bottom)
                    .allowsHitTesting(false)

                    VStack(alignment: .leading, spacing: 8) {
                        HStack(alignment: .bottom, spacing: 8) {
                            VStack(alignment: .leading, spacing: 2) {
                                if let ep = item.resumeEpisodeLabel {
                                    Text(ep)
                                        .font(.system(size: 11.5, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .lineLimit(1)
                                        .cinemaDualTextShadow()
                                }
                                Text(item.remainingMinutesText)
                                    .font(.system(size: 11, weight: .semibold))
                                    .foregroundStyle(ObsidianPalette.textPrimary.opacity(0.92))
                                    .monospacedDigit()
                                    .cinemaDualTextShadow()
                            }
                            Spacer(minLength: 6)

                            // Translucent dark-glass play badge with crisp white play icon (DESIGN_SYSTEM.md)
                            ZStack {
                                Circle()
                                    .fill(Color(red: 12 / 255.0, green: 12 / 255.0, blue: 18 / 255.0).opacity(0.76))
                                    .frame(width: 34, height: 34)
                                Circle()
                                    .strokeBorder(Color.white.opacity(0.24), lineWidth: 0.8)
                                    .frame(width: 34, height: 34)
                                Image(systemName: "play.fill")
                                    .font(.system(size: 12.5, weight: .bold))
                                    .foregroundStyle(Color.white)
                                    .offset(x: 1)
                            }
                        }
                        .padding(.horizontal, 12)

                        GeometryReader { geo in
                            ZStack(alignment: .leading) {
                                Rectangle().fill(Color.black.opacity(0.55))
                                Rectangle()
                                    .fill(ObsidianPalette.accentGold)
                                    .frame(width: max(10, geo.size.width * item.progressFraction))
                            }
                        }
                        .frame(height: 3.5)
                    }
                }
                .frame(width: cardWidth, height: cardHeight)
                .clipShape(RoundedRectangle(cornerRadius: ObsidianMetrics.cardCornerRadius, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: ObsidianMetrics.cardCornerRadius, style: .continuous)
                        .strokeBorder(
                            isHovered ? Color.white.opacity(0.36) : Color.white.opacity(0.15),
                            lineWidth: isHovered ? 1.1 : 0.8
                        )
                )
            }
            .buttonStyle(ObsidianCardFocusButtonStyle(cornerRadius: ObsidianMetrics.cardCornerRadius))
            .accessibilityLabel("继续播放 \(item.title)，\(item.remainingMinutesText)")

            // Sibling Detail Navigation Row tightly anchored 7pt below thumbnail (`[R12-B-P2-03]`)!
            Button(action: onOpenDetail) {
                HStack(spacing: 6) {
                    Text(item.title)
                        .font(.system(size: 13.5, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .lineLimit(1)
                        .truncationMode(.tail)
                    Spacer(minLength: 4)
                    HStack(spacing: 2) {
                        Text(item.kind == .series ? "选集" : "详情")
                            .font(.system(size: 11.5, weight: .medium))
                        Image(systemName: "chevron.right")
                            .font(.system(size: 10, weight: .semibold))
                    }
                    .foregroundStyle(ObsidianPalette.textMuted)
                }
                .padding(.top, 7)
                .frame(width: cardWidth, alignment: .topLeading)
                .frame(minHeight: 34, alignment: .topLeading)
                .contentShape(Rectangle())
            }
            .obsidianRowButton(cornerRadius: 6)
            .accessibilityLabel("查看 \(item.title) 详情与选集")
        }
        .scaleEffect((isHovered && !reduceMotion) ? 1.016 : 1.0)
        .animation(reduceMotion ? nil : .spring(response: 0.25, dampingFraction: 0.84), value: isHovered)
        .onHover { isHovered = $0 }
        .contextMenu {
            Button(action: onResumePlay) {
                Label("继续播放", systemImage: "play.fill")
            }
            Button(action: onRestartFromBeginning) {
                Label("从头开始播放", systemImage: "gobackward")
            }
            Button(action: onOpenDetail) {
                Label("查看影片详情与选集", systemImage: "info.circle")
            }
            Divider()
            Button(action: onMarkWatched) {
                Label("标记为已看", systemImage: "checkmark.circle")
            }
        }
    }
}

// MARK: - Non-Intrusive Action & Undo Toast Banner (All Targets >= 44x44pt)

public struct UndoToastOverlayView: View {
    public let banner: UndoToastBanner
    public let onAction: () -> Void
    public let onDismiss: () -> Void

    public init(banner: UndoToastBanner, onAction: @escaping () -> Void, onDismiss: @escaping () -> Void) {
        self.banner = banner
        self.onAction = onAction
        self.onDismiss = onDismiss
    }

    private var severityIconName: String {
        switch banner.severity {
        case .success: return "checkmark.circle.fill"
        case .info: return "info.circle.fill"
        case .warning: return "exclamationmark.triangle.fill"
        case .error: return "xmark.octagon.fill"
        }
    }

    private var severityIconColor: Color {
        switch banner.severity {
        case .success: return ObsidianPalette.watchedMint
        case .info: return ObsidianPalette.textSecondary
        case .warning: return ObsidianPalette.accentGold
        case .error: return ObsidianPalette.dangerRose
        }
    }

    public var body: some View {
        HStack(spacing: 10) {
            Image(systemName: severityIconName)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(severityIconColor)

            Text(banner.message)
                .obsidianFont(size: 13.5, weight: .medium, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .lineLimit(2)

            if let actionTitle = banner.actionTitle {
                Button(action: onAction) {
                    Text(actionTitle)
                        .font(.system(size: 13, weight: .bold))
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(ObsidianPalette.ctaFill, in: Capsule())
                        .higTouchTarget(minWidth: 52, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianPrimaryCTAButton()
            }

            Button(action: onDismiss) {
                Image(systemName: "xmark")
                    .font(.system(size: 11.5, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .frame(width: 28, height: 28)
                    .background(Color.white.opacity(0.08), in: Circle())
                    .higTouchTarget(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget)
            }
            .obsidianGlassButton()
            .help("关闭提示")
            .accessibilityLabel("关闭提示")
        }
        .padding(.leading, 16)
        .padding(.trailing, 8)
        .padding(.vertical, 4)
        .background(
            Capsule()
                .fill(.ultraThinMaterial)
                .overlay(Capsule().fill(ObsidianPalette.bgElevated.opacity(0.82)))
        )
        .overlay(
            Capsule()
                .strokeBorder(ObsidianPalette.borderGlassHighlight, lineWidth: 0.8)
        )
        .shadow(color: Color.black.opacity(0.45), radius: 18, x: 0, y: 8)
    }
}

/// Cinema Card ButtonStyle providing tactile press + custom white focus border with zero blue system box (`[B7-P2-06]`)!
private struct ObsidianCardFocusButtonStyle: ButtonStyle {
    let cornerRadius: CGFloat
    @Environment(\.isFocused) private var isFocused
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.framaControlFocusSink) private var focusSink
    @State private var focusToken = UUID()

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect((configuration.isPressed && !reduceMotion) ? 0.98 : 1.0)
            .overlay(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .strokeBorder(Color.white.opacity(isFocused ? 0.82 : 0.0), lineWidth: 2.0)
            )
            .focusEffectDisabled()
            .onChange(of: isFocused) { _, focused in
                focusSink?(focused, focusToken)
            }
            .onDisappear {
                focusSink?(false, focusToken)
            }
            .animation(reduceMotion ? nil : .easeOut(duration: 0.14), value: configuration.isPressed)
    }
}
