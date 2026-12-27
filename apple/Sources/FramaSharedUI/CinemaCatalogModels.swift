import Foundation
import FramaCoreKit
import FramaPlayerKit

// MARK: - Unified Navigation & Shell Enumerations

public enum CinemaMediaKind: String, Codable, Equatable, Sendable {
    case movie
    case series
}

public enum FramaNavigationSection: String, CaseIterable, Identifiable, Sendable {
    case home
    case movies
    case series
    case favorites
    case downloads
    case search
    case profileAndSettings

    public var id: String { rawValue }

    public var title: String {
        switch self {
        case .home: return "首页"
        case .movies: return "电影"
        case .series: return "剧集"
        case .favorites: return "收藏"
        case .downloads: return "离线缓存"
        case .search: return "搜索"
        case .profileAndSettings: return "我的"
        }
    }

    public var systemImage: String {
        switch self {
        case .home: return "house"
        case .movies: return "film"
        case .series: return "play.rectangle.on.rectangle"
        case .favorites: return "heart"
        case .downloads: return "arrow.down.circle"
        case .search: return "magnifyingglass"
        case .profileAndSettings: return "person.crop.circle"
        }
    }
}

public enum LibraryQuickFilter: String, CaseIterable, Identifiable, Sendable {
    case all = "全部"
    case unwatched = "未看"
    case hdr4K = "4K HDR"
    case favorites = "已收藏"
    case downloaded = "已缓存"

    public var id: String { rawValue }
}

public enum LibrarySortOption: String, CaseIterable, Identifiable, Sendable {
    case latestAdded = "最新添加"
    case ratingDesc = "评分最高"
    case yearDesc = "上映年份"
    case titleAsc = "片名排序"

    public var id: String { rawValue }
}

public enum LibraryYearDecadeFilter: String, CaseIterable, Identifiable, Sendable {
    case all = "全部年份"
    case y2025Plus = "2025–2026"
    case y2020s = "2020–2024"
    case y2010s = "2010–2019"
    case classicBefore2010 = "2010 以前"

    public var id: String { rawValue }

    public var minYear: UInt32? {
        switch self {
        case .all, .classicBefore2010: return nil
        case .y2025Plus: return 2025
        case .y2020s: return 2020
        case .y2010s: return 2010
        }
    }

    public var maxYear: UInt32? {
        switch self {
        case .all, .y2025Plus: return nil
        case .y2020s: return 2024
        case .y2010s: return 2019
        case .classicBefore2010: return 2009
        }
    }

    public func matches(year: Int) -> Bool {
        if let minY = minYear, year < Int(minY) { return false }
        if let maxY = maxYear, year > Int(maxY) { return false }
        return true
    }
}

public enum CellularStreamingPolicy: String, CaseIterable, Identifiable, Codable, Sendable {
    case balanced1080p8M
    case saver720p3M
    case originalWithConfirmation

    public var id: String { rawValue }

    public var title: String {
        switch self {
        case .balanced1080p8M: return "1080p 均衡画质（8 Mbps，推荐）"
        case .saver720p3M: return "720p 省流模式（3 Mbps）"
        case .originalWithConfirmation: return "原画直出（蜂窝网络播放前提醒）"
        }
    }

    public var shortLabel: String {
        switch self {
        case .balanced1080p8M: return "1080p · 8M"
        case .saver720p3M: return "720p · 3M"
        case .originalWithConfirmation: return "原画直出"
        }
    }

    public var maxBitrateBps: UInt64? {
        switch self {
        case .balanced1080p8M: return 8_000_000
        case .saver720p3M: return 3_000_000
        case .originalWithConfirmation: return nil
        }
    }
}

public enum SleepTimerPreset: Int, CaseIterable, Identifiable, Sendable {
    case off = 0
    case min15 = 15
    case min30 = 30
    case min60 = 60
    case endOfEpisode = -1

    public var id: Int { rawValue }

    public var title: String {
        switch self {
        case .off: return "关闭"
        case .min15: return "15 分钟"
        case .min30: return "30 分钟"
        case .min60: return "60 分钟"
        case .endOfEpisode: return "播完本集"
        }
    }

    public var compactChipTitle: String {
        switch self {
        case .off: return "关闭"
        case .min15: return "15分"
        case .min30: return "30分"
        case .min60: return "60分"
        case .endOfEpisode: return "本集完"
        }
    }

    public func title(for kind: CinemaMediaKind?) -> String {
        if self == .endOfEpisode && kind == .movie {
            return "播完本片"
        }
        return title
    }

    public func compactChipTitle(for kind: CinemaMediaKind?) -> String {
        if self == .endOfEpisode && kind == .movie {
            return "本片完"
        }
        return compactChipTitle
    }
}

public struct TransientPlayerFeedbackHUD: Equatable, Sendable {
    public let id: UUID
    public let systemImage: String
    public let text: String

    public init(id: UUID = UUID(), systemImage: String, text: String) {
        self.id = id
        self.systemImage = systemImage
        self.text = text
    }
}

// MARK: - Presentation Models Bridging Live Rust Core & Optional Showcase Experience

public struct CinemaServerRoute: Identifiable, Equatable, Sendable {
    public let id: String
    public var endpointDatabaseID: Int64?
    public var label: String
    public var url: String
    public var latencyMs: Int?
    public var isSelected: Bool

    public init(
        id: String,
        endpointDatabaseID: Int64? = nil,
        label: String,
        url: String,
        latencyMs: Int?,
        isSelected: Bool
    ) {
        self.id = id
        self.endpointDatabaseID = endpointDatabaseID
        self.label = label
        self.url = url
        self.latencyMs = latencyMs
        self.isSelected = isSelected
    }
}

public struct CinemaServerDescriptor: Identifiable, Equatable, Sendable {
    public let id: String
    public var name: String
    public var serverKind: ServerKind
    public var hostSummary: String
    public var username: String
    public var isLiveCoreAccount: Bool
    public var latencyMs: Int?
    public var routes: [CinemaServerRoute]
    public var lastProbeAt: Date?

    public init(
        id: String,
        name: String,
        serverKind: ServerKind,
        hostSummary: String,
        username: String,
        isLiveCoreAccount: Bool,
        latencyMs: Int?,
        routes: [CinemaServerRoute],
        lastProbeAt: Date? = nil
    ) {
        self.id = id
        self.name = name
        self.serverKind = serverKind
        self.hostSummary = hostSummary
        self.username = username
        self.isLiveCoreAccount = isLiveCoreAccount
        self.latencyMs = latencyMs
        self.routes = routes
        self.lastProbeAt = lastProbeAt
    }
}

public struct CinemaMediaSourceOption: Identifiable, Equatable, Sendable {
    public let id: String
    public let label: String
    public let container: String
    public let resolutionBadge: String
    public let dynamicRangeBadge: String?
    public let videoCodec: String
    public let audioSummary: String
    public let bitrateMbps: Double
    public let isBitrateKnown: Bool
    public let fileSizeText: String

    public init(
        id: String,
        label: String,
        container: String,
        resolutionBadge: String,
        dynamicRangeBadge: String?,
        videoCodec: String,
        audioSummary: String,
        bitrateMbps: Double,
        isBitrateKnown: Bool = true,
        fileSizeText: String
    ) {
        self.id = id
        self.label = label
        self.container = container
        self.resolutionBadge = resolutionBadge
        self.dynamicRangeBadge = dynamicRangeBadge
        self.videoCodec = videoCodec
        self.audioSummary = audioSummary
        self.bitrateMbps = bitrateMbps
        self.isBitrateKnown = isBitrateKnown
        self.fileSizeText = fileSizeText
    }
}

public struct CinemaSeasonDescriptor: Identifiable, Equatable, Sendable {
    public let id: String
    public let seasonNumber: Int
    public let title: String

    public init(id: String, seasonNumber: Int, title: String) {
        self.id = id
        self.seasonNumber = seasonNumber
        self.title = title
    }
}

public struct CinemaEpisodeDescriptor: Identifiable, Equatable, Sendable {
    public let id: String
    public let seriesId: String
    public let seasonNumber: Int
    public let episodeNumber: Int
    public let title: String
    public let overview: String
    public let durationSec: Double
    public var watchedSec: Double
    public var isPlayed: Bool
    public let stillArtwork: String?
    public var introStartSec: Double?
    public var introEndSec: Double?
    public var creditsStartSec: Double?

    public init(
        id: String,
        seriesId: String,
        seasonNumber: Int,
        episodeNumber: Int,
        title: String,
        overview: String,
        durationSec: Double,
        watchedSec: Double = 0,
        isPlayed: Bool = false,
        stillArtwork: String? = nil,
        introStartSec: Double? = nil,
        introEndSec: Double? = nil,
        creditsStartSec: Double? = nil
    ) {
        self.id = id
        self.seriesId = seriesId
        self.seasonNumber = seasonNumber
        self.episodeNumber = episodeNumber
        self.title = title
        self.overview = overview
        self.durationSec = durationSec
        self.watchedSec = watchedSec
        self.isPlayed = isPlayed
        self.stillArtwork = stillArtwork
        self.introStartSec = introStartSec
        self.introEndSec = introEndSec
        self.creditsStartSec = creditsStartSec
    }

    public var codeLabel: String {
        String(format: "S%02dE%02d", seasonNumber, episodeNumber)
    }

    public var progressFraction: Double {
        guard durationSec > 0 else { return 0 }
        return min(1.0, max(0.0, watchedSec / durationSec))
    }
}

public struct CinemaCastMember: Identifiable, Equatable, Sendable {
    public let id: String
    public let name: String
    public let roleName: String
    public let imageUrl: String?

    public init(id: String, name: String, roleName: String, imageUrl: String? = nil) {
        self.id = id
        self.name = name
        self.roleName = roleName
        self.imageUrl = imageUrl
    }
}

public struct CinemaCatalogItem: Identifiable, Equatable, Sendable {
    public let id: String
    public let serverId: String
    public let isLiveCoreItem: Bool
    public let kind: CinemaMediaKind
    public var seriesId: String?
    public var isEpisodeResumeCard: Bool
    public var title: String
    public var originalTitle: String?
    public var tagline: String
    public var overview: String
    public var year: Int
    public var communityRating: Double
    public var contentRating: String
    public var isKidsFriendly: Bool
    public var genres: [String]
    public var durationSec: Double
    public var resumePositionSec: Double
    public var resumeEpisodeLabel: String?
    public var isWatched: Bool
    public var isFavorite: Bool
    public var posterArtwork: String?
    public var backdropArtwork: String?
    public var hdrBadge: String?
    public var sources: [CinemaMediaSourceOption]
    public var seasonDescriptors: [CinemaSeasonDescriptor]
    public var seasons: [Int: [CinemaEpisodeDescriptor]]
    public var cast: [CinemaCastMember]
    public var introStartSec: Double?
    public var introEndSec: Double?
    public var creditsStartSec: Double?
    public var localMediaFileURL: URL?

    public init(
        id: String,
        serverId: String,
        isLiveCoreItem: Bool = false,
        kind: CinemaMediaKind,
        seriesId: String? = nil,
        isEpisodeResumeCard: Bool = false,
        title: String,
        originalTitle: String? = nil,
        tagline: String = "",
        overview: String,
        year: Int,
        communityRating: Double,
        contentRating: String,
        isKidsFriendly: Bool,
        genres: [String],
        durationSec: Double,
        resumePositionSec: Double = 0,
        resumeEpisodeLabel: String? = nil,
        isWatched: Bool = false,
        isFavorite: Bool = false,
        posterArtwork: String?,
        backdropArtwork: String?,
        hdrBadge: String?,
        sources: [CinemaMediaSourceOption],
        seasonDescriptors: [CinemaSeasonDescriptor] = [],
        seasons: [Int: [CinemaEpisodeDescriptor]] = [:],
        cast: [CinemaCastMember] = [],
        introStartSec: Double? = nil,
        introEndSec: Double? = nil,
        creditsStartSec: Double? = nil,
        localMediaFileURL: URL? = nil
    ) {
        self.id = id
        self.serverId = serverId
        self.isLiveCoreItem = isLiveCoreItem
        self.kind = kind
        self.seriesId = seriesId
        self.isEpisodeResumeCard = isEpisodeResumeCard
        self.title = title
        self.originalTitle = originalTitle
        self.tagline = tagline
        self.overview = overview
        self.year = year
        self.communityRating = communityRating
        self.contentRating = contentRating
        self.isKidsFriendly = isKidsFriendly
        self.genres = genres
        self.durationSec = durationSec
        self.resumePositionSec = resumePositionSec
        self.resumeEpisodeLabel = resumeEpisodeLabel
        self.isWatched = isWatched
        self.isFavorite = isFavorite
        self.posterArtwork = posterArtwork
        self.backdropArtwork = backdropArtwork
        self.hdrBadge = hdrBadge
        self.sources = sources
        self.seasonDescriptors = seasonDescriptors
        self.seasons = seasons
        self.cast = cast
        self.introStartSec = introStartSec
        self.introEndSec = introEndSec
        self.creditsStartSec = creditsStartSec
        self.localMediaFileURL = localMediaFileURL
    }

    public var sortedSeasonNumbers: [Int] {
        if !seasonDescriptors.isEmpty {
            return seasonDescriptors.map(\.seasonNumber).sorted()
        }
        return seasons.keys.sorted()
    }

    public var progressFraction: Double {
        guard durationSec > 0 else { return 0 }
        return min(1.0, max(0.0, resumePositionSec / durationSec))
    }

    public var remainingMinutesText: String {
        let remain = max(1, Int(((durationSec - resumePositionSec) / 60.0).rounded()))
        return "剩余 \(remain) 分钟"
    }

    public var runtimeText: String {
        let mins = max(1, Int((durationSec / 60.0).rounded()))
        if kind == .series {
            let seasonCount = max(1, sortedSeasonNumbers.count)
            return "\(seasonCount) 季 · 单集约 \(mins) 分钟"
        }
        if mins >= 60 {
            return "\(mins / 60) 小时 \(mins % 60) 分钟"
        }
        return "\(mins) 分钟"
    }

    public func seasonDisplayTitle(for seasonNum: Int) -> String {
        if seasonNum == 0 {
            if let custom = seasonDescriptors.first(where: { $0.seasonNumber == 0 })?.title.trimmingCharacters(in: .whitespacesAndNewlines),
               !custom.isEmpty,
               custom != "第 0 季"
            {
                return custom
            }
            return "特别篇"
        }
        return "第 \(seasonNum) 季"
    }
}

public struct SubtitleAttachmentScopeKey: Hashable, Sendable {
    public let profileId: String
    public let serverId: String
    public let itemId: String
    public let episodeId: String
    public let mediaSourceId: String

    public init(profileId: String, serverId: String, itemId: String, episodeId: String, mediaSourceId: String) {
        self.profileId = profileId
        self.serverId = serverId
        self.itemId = itemId
        self.episodeId = episodeId
        self.mediaSourceId = mediaSourceId
    }
}

public enum ToastSeverity: String, Sendable, Equatable {
    case success
    case info
    case warning
    case error

    public static func infer(from message: String) -> ToastSeverity {
        let m = message
        if m.contains("失败") || m.contains("异常") || m.contains("错误") || m.contains("拒绝")
            || m.contains("不支持") || m.contains("过期") || m.contains("失效") || m.contains("不足")
            || m.contains("无法") || m.contains("不存在")
        {
            return .error
        }
        if m.contains("锁定") || m.contains("阻止") || m.contains("儿童模式") || m.contains("挂起")
            || m.contains("暂停") || m.contains("限制") || m.contains("请先")
        {
            return .warning
        }
        if m.contains("已") || m.contains("完成") || m.contains("成功") || m.contains("保存")
            || m.contains("恢复") || m.contains("连接") || m.contains("开启")
        {
            return .success
        }
        return .info
    }
}

public struct UndoToastBanner: Identifiable, Equatable, Sendable {
    public let id = UUID()
    public let message: String
    public let actionTitle: String?
    public let severity: ToastSeverity

    public init(message: String, actionTitle: String? = nil, severity: ToastSeverity? = nil) {
        self.message = message
        self.actionTitle = actionTitle
        self.severity = severity ?? ToastSeverity.infer(from: message)
    }
}

// MARK: - Curated Cinema Showcase Catalog (RFC 2606 Domains, Zero Engineering Jargon, Full Shelf Density)

public enum BuiltinShowcaseCatalog {
    public static func defaultServers() -> [CinemaServerDescriptor] {
        [
            CinemaServerDescriptor(
                id: "showcase-emby-main",
                name: "客厅星云影库",
                serverKind: .emby,
                hostSummary: "内置 4K HDR 体验片单",
                username: "suarez",
                isLiveCoreAccount: false,
                latencyMs: nil,
                routes: [
                    CinemaServerRoute(id: "r1", label: "内置体验片源", url: "https://emby.nebula.home.example:8920", latencyMs: nil, isSelected: true),
                ],
                lastProbeAt: nil
            ),
            CinemaServerDescriptor(
                id: "showcase-fnos-nas",
                name: "书房飞牛 NAS",
                serverKind: .fnOs,
                hostSummary: "内置音乐与纪实样片",
                username: "cinema",
                isLiveCoreAccount: false,
                latencyMs: nil,
                routes: [
                    CinemaServerRoute(id: "fn-r1", label: "内置体验片源", url: "http://fnos-study.lan.example:5666", latencyMs: nil, isSelected: true),
                ],
                lastProbeAt: nil
            ),
        ]
    }

    public static func defaultItems() -> [CinemaCatalogItem] {
        var orbitalSeasons: [Int: [CinemaEpisodeDescriptor]] = [:]
        for s in 1...4 {
            orbitalSeasons[s] = (1...12).map { e in
                let dur: Double = 3120
                let watched: Double = (s == 1 && e < 3) ? dur : ((s == 1 && e == 3) ? 1480 : 0)
                return CinemaEpisodeDescriptor(
                    id: "ep-orbital-s\(s)e\(e)",
                    seriesId: "item-orbital-horizon",
                    seasonNumber: s,
                    episodeNumber: e,
                    title: e == 1 ? "轨道黎明与引力盲区" : "远日点回声 #\(e)",
                    overview: "测绘船在木卫二冰壳裂隙捕捉到异常低频脉冲，舰桥团队必须在日食窗口关闭前完成姿态校准。",
                    durationSec: dur,
                    watchedSec: watched,
                    isPlayed: s == 1 && e < 3,
                    stillArtwork: e % 2 == 0 ? "bundle://hero-orbital.jpg" : "bundle://player-frame.jpg",
                    introStartSec: 5,
                    introEndSec: 45,
                    creditsStartSec: dur - 75
                )
            }
        }

        let fjordEpisodeTitles: [String] = [
            "极昼雪原与正午冰川",
            "巴伦支海逆光流冰线",
            "百年气象站银盐底片",
            "北纬七十八度信风航标",
            "冰舌裂隙声学测绘",
            "斯瓦尔巴午夜太阳",
            "海雾深处的第七灯塔",
            "重返极地子午线",
        ]
        let fjordEpisodeOverviews: [String] = [
            "科考队抵达北纬 78 度斯瓦尔巴正午冰原，迎着极昼强光勘测百年航标方位与冰川退缩基线。",
            "破冰考察船贴着巴伦支海逆光浮冰线航行，记录北极暖流交汇处海鸟群落与碎冰声景。",
            "在废弃木质气象站暗房内抢救出二十世纪初银盐玻璃干板，还原百年前极地航线坐标。",
            "顶着八级极地信风徒步穿越海岸冰脊，为三座失联的古航标重新校准太阳能信标灯。",
            "将水下声学阵列沉入百米深的冰舌裂隙，捕捉万年冰川崩解入海前的低频共振脉冲。",
            "午夜零点的金色太阳低悬在冰峡湾海平线上，延时摄影完整记录永昼光影的色彩流转。",
            "穿过浓重平流海雾登上孤岛断崖，尘封七十年的第七号铸铁灯塔在暮色中再次点亮。",
            "汇总三年极地影像与航海日志，科考船在初冬极夜降临前驶过子午线返航。",
        ]
        let fjordStills: [String] = [
            SyntheticArtworkPreset.extremeSunsetSnow.rawValue,
            SyntheticArtworkPreset.alpineGlacierExpress.rawValue,
            "bundle://poster-nordic-fjord.jpg",
            SyntheticArtworkPreset.extremeSunsetSnow.rawValue,
        ]
        var fjordSeasons: [Int: [CinemaEpisodeDescriptor]] = [:]
        for s in 1...2 {
            fjordSeasons[s] = (1...8).map { e in
                let epTitle = fjordEpisodeTitles[(e - 1) % fjordEpisodeTitles.count]
                let epOverview = fjordEpisodeOverviews[(e - 1) % fjordEpisodeOverviews.count]
                let epStill = fjordStills[(e - 1) % fjordStills.count]
                return CinemaEpisodeDescriptor(
                    id: "ep-fjord-s\(s)e\(e)",
                    seriesId: "item-nordic-whiteout",
                    seasonNumber: s,
                    episodeNumber: e,
                    title: epTitle,
                    overview: epOverview,
                    durationSec: 2700,
                    watchedSec: (s == 1 && e == 1) ? 860 : 0,
                    isPlayed: false,
                    stillArtwork: epStill,
                    introStartSec: 12,
                    introEndSec: 42,
                    creditsStartSec: 2620
                )
            }
        }

        var kidsSeasons: [Int: [CinemaEpisodeDescriptor]] = [:]
        kidsSeasons[1] = (1...10).map { e in
            CinemaEpisodeDescriptor(
                id: "ep-kids-sky-s1e\(e)",
                seriesId: "item-anime-sky-wind",
                seasonNumber: 1,
                episodeNumber: e,
                title: "云端风车与晴空信使",
                overview: "乘着晨风滑翔翼穿过浮云山谷，小邮差把装着星砂八音盒的包裹送到山顶灯塔。",
                durationSec: 1440,
                watchedSec: e == 1 ? 620 : 0,
                isPlayed: false,
                stillArtwork: "bundle://poster-anime-sky.jpg",
                introStartSec: 5,
                introEndSec: 65,
                creditsStartSec: 1360
            )
        }

        var alpineSeasons: [Int: [CinemaEpisodeDescriptor]] = [:]
        for s in 1...3 {
            alpineSeasons[s] = (1...6).map { e in
                CinemaEpisodeDescriptor(
                    id: "ep-alpine-s\(s)e\(e)",
                    seriesId: "item-alpine-rail",
                    seasonNumber: s,
                    episodeNumber: e,
                    title: "穿越冰川隘口的窄轨列车",
                    overview: "沿着海拔两千米的阿尔卑斯石拱桥缓缓攀升，记录百年齿轨铁路四季更迭的壮丽风景。",
                    durationSec: 2880,
                    stillArtwork: "bundle://poster-nordic-fjord.jpg",
                    introStartSec: 8,
                    introEndSec: 52,
                    creditsStartSec: 2800
                )
            }
        }

        let mainServer = "showcase-emby-main"

        return [
            // --- 6 Feature Movies (Fills 1440pt Desktop Shelf Completely With Zero Empty Void) ---
            CinemaCatalogItem(
                id: "item-desert-eclipse",
                serverId: mainServer,
                kind: .movie,
                title: "赤沙日食",
                originalTitle: "Eclipse Over Rub' al Khali",
                tagline: "当全日食阴影掠过八百里赤红沙海，唯一的模拟电台重新响起。",
                overview: "独立天体摄影师与退役气象领航员深入阿拉伯腹地无人沙海追逐百年一遇的日全食，在烈日高光与骤降暮色之间揭开三十年前失踪科考队的最后航迹。",
                year: 2025,
                communityRating: 9.1,
                contentRating: "PG-13",
                isKidsFriendly: false,
                genres: ["科幻", "冒险", "剧情"],
                durationSec: 7980,
                resumePositionSec: 2640,
                isWatched: false,
                isFavorite: true,
                posterArtwork: "bundle://poster-desert.jpg",
                backdropArtwork: "bundle://hero-desert-eclipse.jpg",
                hdrBadge: "4K DV",
                sources: [
                    CinemaMediaSourceOption(id: "src-desert-remux", label: "4K Dolby Vision · TrueHD 7.1", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "Dolby Vision / HDR10", videoCodec: "HEVC Main10", audioSummary: "TrueHD Atmos 7.1 + 国语 EAC3", bitrateMbps: 68.4, fileSizeText: "63.5 GB"),
                    CinemaMediaSourceOption(id: "src-desert-webdl", label: "4K HDR10 臻享版 · EAC3 5.1", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "EAC3 5.1 + AAC 2.0", bitrateMbps: 22.8, fileSizeText: "21.2 GB"),
                    CinemaMediaSourceOption(id: "src-desert-1080p", label: "1080p 均衡版 · AAC 2.0", container: "MP4 · 原画直出", resolutionBadge: "1920×1080", dynamicRangeBadge: nil, videoCodec: "H.264 High", audioSummary: "Stereo AAC 2.0", bitrateMbps: 7.4, fileSizeText: "6.8 GB"),
                ],
                cast: [
                    CinemaCastMember(id: "c-lin", name: "林知远", roleName: "顾行舟"),
                    CinemaCastMember(id: "c-nadia", name: "Nadia Al-Mansoor", roleName: "萨米拉"),
                    CinemaCastMember(id: "c-chen", name: "陈曜", roleName: "周站长"),
                ],
                introStartSec: 12,
                introEndSec: 48,
                creditsStartSec: 7620
            ),
            CinemaCatalogItem(
                id: "item-neon-rain",
                serverId: mainServer,
                kind: .movie,
                title: "霓虹夜雨录",
                originalTitle: "Nocturne in Neon Rain",
                tagline: "零点四十分的环城高架桥，雨水把所有底片洗成冷蓝与琥珀。",
                overview: "旧港区声学修复师在整理一盘受损开盘磁带时意外还原出一桩尘封悬案的现场环境音，在暴雨夜穿梭于地下爵士俱乐部与高架电车站之间追查真相。",
                year: 2024,
                communityRating: 8.7,
                contentRating: "R",
                isKidsFriendly: false,
                genres: ["悬疑", "犯罪", "剧情"],
                durationSec: 7080,
                posterArtwork: "bundle://poster-neon-rain.jpg",
                backdropArtwork: "bundle://hero-neon-rain.jpg",
                hdrBadge: "4K DV",
                sources: [
                    CinemaMediaSourceOption(id: "src-neon-dv", label: "4K Dolby Vision · FLAC 5.1", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "Dolby Vision", videoCodec: "HEVC Main10", audioSummary: "FLAC 5.1 + 导演评论音轨", bitrateMbps: 48.5, fileSizeText: "41.8 GB"),
                ],
                cast: [CinemaCastMember(id: "c-chen", name: "陈曜", roleName: "陆声")]
            ),
            CinemaCatalogItem(
                id: "item-shanghai-noir",
                serverId: mainServer,
                kind: .movie,
                title: "外滩迷雾一九三七",
                originalTitle: "Bund Mist 1937",
                tagline: "暗房红灯熄灭之前，电报密码藏在第三格银盐底片里。",
                overview: "4K 35mm 胶片扫描修复黑白影调电影，细腻呈现银盐颗粒质感与冷峻深邃的暗部层次。",
                year: 2023,
                communityRating: 8.6,
                contentRating: "PG-13",
                isKidsFriendly: false,
                genres: ["历史", "悬疑", "剧情"],
                durationSec: 7440,
                resumePositionSec: 7440,
                isWatched: true,
                isFavorite: true,
                posterArtwork: "bundle://poster-shanghai-noir.jpg",
                backdropArtwork: "bundle://player-frame.jpg",
                hdrBadge: "4K HDR",
                sources: [
                    CinemaMediaSourceOption(id: "src-noir-4k", label: "4K 胶片修复母带 · TrueHD 5.1", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "TrueHD 5.1", bitrateMbps: 54.0, fileSizeText: "46.9 GB"),
                ],
                cast: [CinemaCastMember(id: "c-lin", name: "林知远", roleName: "沈默")]
            ),
            CinemaCatalogItem(
                id: "item-fjord-voyage",
                serverId: mainServer,
                kind: .movie,
                title: "北纬七十八度信风",
                originalTitle: "Trade Winds of 78° North",
                tagline: "在最后一座木质灯塔熄火前，驶过格陵兰海的浮冰线。",
                overview: "远洋帆船独立穿过北大西洋秋季风暴带，以自然主义长镜头记录极地海湾的静谧与壮阔。",
                year: 2025,
                communityRating: 8.9,
                contentRating: "G",
                isKidsFriendly: true,
                genres: ["冒险", "自然", "家庭"],
                durationSec: 6720,
                posterArtwork: "bundle://poster-nordic-fjord.jpg",
                backdropArtwork: "bundle://poster-nordic-fjord.jpg",
                hdrBadge: "4K HDR",
                sources: [
                    CinemaMediaSourceOption(id: "src-voyage-4k", label: "4K HDR10 · DTS-HD 5.1", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "DTS-HD MA 5.1", bitrateMbps: 39.0, fileSizeText: "31.4 GB"),
                ],
                cast: [CinemaCastMember(id: "c-freja", name: "Freja Lindqvist", roleName: "船长")]
            ),
            CinemaCatalogItem(
                id: "item-lagrange-silent",
                serverId: mainServer,
                kind: .movie,
                title: "静默拉格朗日点",
                originalTitle: "Silent Lagrange",
                tagline: "地月引力平衡点上漂浮的观测舱，收到来自地球背面的回音。",
                overview: "驻守地月 L2 中继站的天体物理学家在太阳风暴断联的七十二小时里，独自完成望远镜镜片姿态抢修。",
                year: 2026,
                communityRating: 9.0,
                contentRating: "PG",
                isKidsFriendly: true,
                genres: ["科幻", "剧情"],
                durationSec: 7320,
                posterArtwork: "bundle://poster-orbital.jpg",
                backdropArtwork: "bundle://hero-orbital.jpg",
                hdrBadge: "4K DV",
                sources: [
                    CinemaMediaSourceOption(id: "src-lagrange-dv", label: "4K Dolby Vision · Atmos 7.1", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "Dolby Vision", videoCodec: "HEVC Main10", audioSummary: "TrueHD Atmos 7.1", bitrateMbps: 58.0, fileSizeText: "50.2 GB"),
                ],
                cast: [CinemaCastMember(id: "c-su", name: "苏岚", roleName: "林博士")]
            ),
            CinemaCatalogItem(
                id: "item-cloud-clockmaker",
                serverId: mainServer,
                kind: .movie,
                title: "云海钟表匠",
                originalTitle: "Clockmaker Above the Mist",
                tagline: "齿轮转动一圈，山谷里的晨雾便散开一寸。",
                overview: "手绘水彩质感奇幻动画长片，讲述少年学徒修复高山天文钟、唤醒四季候鸟航线的温暖故事。",
                year: 2024,
                communityRating: 8.8,
                contentRating: "G",
                isKidsFriendly: true,
                genres: ["动画", "家庭", "奇幻"],
                durationSec: 6180,
                posterArtwork: "bundle://poster-anime-sky.jpg",
                backdropArtwork: SyntheticArtworkPreset.kidsMeadowAdventure.rawValue,
                hdrBadge: "4K HDR",
                sources: [
                    CinemaMediaSourceOption(id: "src-clock-4k", label: "4K 手绘母带 · 双语 FLAC", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "国语 / 日语 FLAC 5.1", bitrateMbps: 26.5, fileSizeText: "19.8 GB"),
                ],
                cast: [CinemaCastMember(id: "c-su", name: "苏岚", roleName: "配音")]
            ),

            // --- Multi-Season Series & Documentaries ---
            CinemaCatalogItem(
                id: "item-orbital-horizon",
                serverId: mainServer,
                kind: .series,
                title: "深空测绘局",
                originalTitle: "Cartographers of the Outer Rim",
                tagline: "四十二亿公里外的每一次轨道修正，都决定着人类边界的坐标。",
                overview: "横跨四季四十八集的硬核深空纪实剧集。跟随外太阳系测绘舰队从木卫二冰洋一路航向柯伊伯带边缘，以克制冷峻的镜头呈现深空工程与人性抉择。",
                year: 2026,
                communityRating: 9.4,
                contentRating: "PG-13",
                isKidsFriendly: false,
                genres: ["科幻", "剧集", "悬疑"],
                durationSec: 3120,
                resumePositionSec: 1480,
                resumeEpisodeLabel: "S01E03 · 远日点回声 #3",
                isWatched: false,
                isFavorite: true,
                posterArtwork: "bundle://poster-orbital.jpg",
                backdropArtwork: "bundle://hero-orbital.jpg",
                hdrBadge: "4K HDR",
                sources: [
                    CinemaMediaSourceOption(id: "src-orbital-4k", label: "4K HDR10 母带 · DTS-HD MA 5.1", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "DTS-HD MA 5.1 + 双语 ASS 字幕", bitrateMbps: 34.2, fileSizeText: "12.4 GB / 集"),
                    CinemaMediaSourceOption(id: "src-orbital-1080", label: "1080p HEVC 均衡版 · AAC 2.0", container: "MKV · 原画直出", resolutionBadge: "1920×1080", dynamicRangeBadge: nil, videoCodec: "HEVC Main10", audioSummary: "AAC 2.0", bitrateMbps: 6.5, fileSizeText: "2.3 GB / 集"),
                ],
                seasons: orbitalSeasons,
                cast: [
                    CinemaCastMember(id: "c-lin", name: "林知远", roleName: "沈舰长"),
                    CinemaCastMember(id: "c-su", name: "苏岚", roleName: "首席轨道工程师"),
                    CinemaCastMember(id: "c-kaito", name: "佐藤海斗", roleName: "深空通信官"),
                ],
                introStartSec: 5,
                introEndSec: 45,
                creditsStartSec: 3045
            ),
            CinemaCatalogItem(
                id: "item-nordic-whiteout",
                serverId: mainServer,
                kind: .series,
                title: "在极昼雪原与落日余晖尽头寻找失落的第七号星际灯塔：导演剪辑终极修复版",
                originalTitle: "Beyond the Perpetual Whiteout Horizon and Golden Dusk: The Complete Archival Restoration Edition",
                tagline: "斯瓦尔巴群岛百年极昼科考档案，见证纯白冰原尽头的金色落日。",
                overview: "全程实拍于北极圈斯瓦尔巴群岛正午极昼雪原与巴伦支海逆光冰面。科考队耗时三年修复二十世纪初极地气象站的珍贵胶片与航海日志，重返冰川深处的第七号观测灯塔。",
                year: 2026,
                communityRating: 9.3,
                contentRating: "G",
                isKidsFriendly: true,
                genres: ["纪录", "自然", "家庭"],
                durationSec: 2700,
                resumePositionSec: 860,
                resumeEpisodeLabel: "S01E01 · 极昼雪原与正午冰川",
                isWatched: false,
                isFavorite: false,
                posterArtwork: "bundle://poster-nordic-fjord.jpg",
                backdropArtwork: SyntheticArtworkPreset.extremeSunsetSnow.rawValue,
                hdrBadge: "4K HDR",
                sources: [
                    CinemaMediaSourceOption(id: "src-whiteout-hdr10", label: "4K HDR10 典藏版 · 双音轨 ASS", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "国语 EAC3 + English AAC + 双语 ASS", bitrateMbps: 42.0, fileSizeText: "13.1 GB / 集"),
                ],
                seasons: fjordSeasons,
                cast: [
                    CinemaCastMember(id: "c-freja", name: "Freja Lindqvist", roleName: "极地冰川学者"),
                    CinemaCastMember(id: "c-su", name: "苏岚", roleName: "中文旁白"),
                ],
                introStartSec: 12,
                introEndSec: 42,
                creditsStartSec: 2620
            ),
            CinemaCatalogItem(
                id: "item-anime-sky-wind",
                serverId: mainServer,
                kind: .series,
                title: "晴空风信子",
                originalTitle: "Zephyr Post Above the Clouds",
                tagline: "每一封穿过云海的信，都带着山谷花田的温度。",
                overview: "温暖治愈的合家欢手绘动画剧集，支持多字体特效歌词与双语配音无缝切换。",
                year: 2025,
                communityRating: 9.0,
                contentRating: "G",
                isKidsFriendly: true,
                genres: ["动画", "家庭", "奇幻"],
                durationSec: 1440,
                resumePositionSec: 620,
                resumeEpisodeLabel: "S01E01 · 云端风车与晴空信使",
                isWatched: false,
                isFavorite: true,
                posterArtwork: "bundle://poster-anime-sky.jpg",
                backdropArtwork: "bundle://poster-anime-sky.jpg",
                hdrBadge: "4K HDR",
                sources: [
                    CinemaMediaSourceOption(id: "src-sky-ass", label: "4K 手绘重制版 · 双语 FLAC + ASS", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "国语 / 日语 FLAC 2.0 + ASS 字幕", bitrateMbps: 19.6, fileSizeText: "3.4 GB / 话"),
                ],
                seasons: kidsSeasons,
                cast: [CinemaCastMember(id: "c-su", name: "苏岚", roleName: "艾莉（配音）")],
                introStartSec: 5,
                introEndSec: 65,
                creditsStartSec: 1360
            ),
            CinemaCatalogItem(
                id: "item-alpine-rail",
                serverId: mainServer,
                kind: .series,
                title: "阿尔卑斯冰川铁道纪行",
                originalTitle: "Glacier Rail Chronicles",
                tagline: "穿过三十七座石拱桥与万年冰舌的慢行旅程。",
                overview: "三季十八集高帧率风光纪录剧集，以车头全景机位带观众横跨瑞士与奥地利雪山铁道。",
                year: 2025,
                communityRating: 9.1,
                contentRating: "G",
                isKidsFriendly: true,
                genres: ["纪录", "自然", "家庭"],
                durationSec: 2880,
                posterArtwork: SyntheticArtworkPreset.alpineGlacierExpress.rawValue,
                backdropArtwork: SyntheticArtworkPreset.alpineGlacierExpress.rawValue,
                hdrBadge: "4K HDR",
                sources: [
                    CinemaMediaSourceOption(id: "src-alpine-4k", label: "4K 60fps HDR10 · PCM 2.0", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "Stereo PCM", bitrateMbps: 45.0, fileSizeText: "9.2 GB / 集"),
                ],
                seasons: alpineSeasons
            ),
            // Secondary showcase server distinct item so switching showcase servers visibly updates catalog!
            CinemaCatalogItem(
                id: "item-fnos-harbor-jazz",
                serverId: "showcase-fnos-nas",
                kind: .movie,
                title: "海港午夜蓝调",
                originalTitle: "Harbor Midnight Blues",
                tagline: "书房飞牛 NAS 独立典藏音乐纪实长片。",
                overview: "记录横滨与上海两座港口城市独立爵士乐手跨洋合奏的现场录音母带电影。",
                year: 2025,
                communityRating: 8.9,
                contentRating: "PG",
                isKidsFriendly: true,
                genres: ["音乐", "纪录"],
                durationSec: 6300,
                posterArtwork: "bundle://poster-neon-rain.jpg",
                backdropArtwork: SyntheticArtworkPreset.midnightJazzHarbor.rawValue,
                hdrBadge: "4K HDR",
                sources: [
                    CinemaMediaSourceOption(id: "src-jazz-flac", label: "4K HDR10 · 96kHz/24bit FLAC", container: "MKV · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "Hi-Res FLAC 5.1", bitrateMbps: 38.0, fileSizeText: "28.4 GB"),
                ]
            ),
            CinemaCatalogItem(
                id: "item-fnos-kyoto-rain",
                serverId: "showcase-fnos-nas",
                kind: .movie,
                title: "鸭川四季雨声",
                originalTitle: "Four Seasons of Kamogawa Rain",
                tagline: "全景环境声收录的自然治愈慢电影。",
                overview: "以无旁白长镜头与双耳空间音频记录四季雨水落在石板路、竹林与古桥上的细腻声景。",
                year: 2025,
                communityRating: 9.0,
                contentRating: "G",
                isKidsFriendly: true,
                genres: ["自然", "纪录", "家庭"],
                durationSec: 5400,
                posterArtwork: "bundle://poster-anime-sky.jpg",
                backdropArtwork: SyntheticArtworkPreset.kidsMeadowAdventure.rawValue,
                hdrBadge: "4K HDR",
                sources: [
                    CinemaMediaSourceOption(id: "src-kyoto-4k", label: "4K HDR10 · PCM 5.1", container: "MP4 · 原画直出", resolutionBadge: "3840×2160", dynamicRangeBadge: "HDR10", videoCodec: "HEVC Main10", audioSummary: "LPCM 5.1", bitrateMbps: 31.0, fileSizeText: "21.8 GB"),
                ]
            ),
        ]
    }
}
