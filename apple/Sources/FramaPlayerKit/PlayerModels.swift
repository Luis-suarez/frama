import CoreGraphics
import Foundation

public enum FramaPlaybackState: Equatable, Sendable {
    case idle
    case loading
    case buffering
    case playing
    case paused
    case ended
    case failed(String)

    public var isActivePlaying: Bool {
        if case .playing = self { return true }
        return false
    }

    public var isFailed: Bool {
        if case .failed = self { return true }
        return false
    }
}

public enum FramaToneMappingMode: String, CaseIterable, Identifiable, Sendable {
    case edr = "edr"
    case bt2020 = "bt2020"
    case sdr = "sdr"

    public var id: String { rawValue }

    public var title: String {
        switch self {
        case .edr: return "HDR 原生高动态（推荐）"
        case .bt2020: return "HDR 影院暗房"
        case .sdr: return "SDR 标准映射"
        }
    }

    public var subtitle: String {
        switch self {
        case .edr: return "释放 Apple XDR / Liquid Retina 原生高光与暗部层次"
        case .bt2020: return "忠实还原母带暗部细节，适合关灯沉浸观影"
        case .sdr: return "适配普通显示器，柔和抑制强高光过曝与发灰"
        }
    }

    public var badgeLabel: String {
        switch self {
        case .edr: return "HDR 高动态"
        case .bt2020: return "HDR 影院"
        case .sdr: return "SDR 标准"
        }
    }
}

public enum FramaAspectMode: String, CaseIterable, Identifiable, Sendable {
    case fit = "fit"
    case fill = "fill"
    case widescreen16x9 = "16-9"

    public var id: String { rawValue }

    public var label: String {
        switch self {
        case .fit: return "原始比例"
        case .fill: return "铺满去黑边"
        case .widescreen16x9: return "16:9 宽银幕"
        }
    }
}

public enum FramaSleepTimerOption: String, CaseIterable, Identifiable, Sendable {
    case off = "off"
    case minutes15 = "15m"
    case minutes30 = "30m"
    case minutes60 = "60m"
    case endOfEpisode = "end"

    public var id: String { rawValue }

    public var label: String {
        switch self {
        case .off: return "关闭"
        case .minutes15: return "15 分钟"
        case .minutes30: return "30 分钟"
        case .minutes60: return "60 分钟"
        case .endOfEpisode: return "播完本集"
        }
    }

    public var shortLabel: String {
        switch self {
        case .off: return "关"
        case .minutes15: return "15m"
        case .minutes30: return "30m"
        case .minutes60: return "60m"
        case .endOfEpisode: return "播完"
        }
    }

    public var durationSeconds: TimeInterval? {
        switch self {
        case .off, .endOfEpisode: return nil
        case .minutes15: return 15 * 60
        case .minutes30: return 30 * 60
        case .minutes60: return 60 * 60
        }
    }
}

public struct FramaPlayerTrack: Identifiable, Equatable, Sendable {
    public enum Kind: String, Sendable {
        case audio
        case subtitle
    }

    public let id: String
    public let kind: Kind
    public let mpvTrackID: Int
    public let title: String
    public let language: String?
    public let codec: String?
    public let channels: Int?
    public let isDefault: Bool
    public let isExternal: Bool
    public let isLocalFile: Bool
    public let externalURL: URL?

    public init(
        id: String,
        kind: Kind,
        mpvTrackID: Int,
        title: String,
        language: String? = nil,
        codec: String? = nil,
        channels: Int? = nil,
        isDefault: Bool = false,
        isExternal: Bool = false,
        isLocalFile: Bool = false,
        externalURL: URL? = nil
    ) {
        self.id = id
        self.kind = kind
        self.mpvTrackID = mpvTrackID
        self.title = title
        self.language = language
        self.codec = codec
        self.channels = channels
        self.isDefault = isDefault
        self.isExternal = isExternal
        self.isLocalFile = isLocalFile
        self.externalURL = externalURL
    }

    public var subtitleSummary: String {
        var parts: [String] = []
        if let codec, !codec.isEmpty {
            parts.append(codec.uppercased())
        }
        if let channels, channels > 0 {
            parts.append("\(channels)ch")
        }
        if let language, !language.isEmpty {
            parts.append(language)
        }
        if isLocalFile {
            parts.append("本地挂载")
        } else if isExternal {
            parts.append("外挂")
        }
        return parts.isEmpty ? "原画轨道" : parts.joined(separator: " · ")
    }
}

public struct FramaRealtimeDiagnostics: Equatable, Sendable {
    public var engineName: String
    public var ffmpegLGPLVerified: Bool
    public var hardwareDecoder: String
    public var videoCodec: String
    public var audioCodec: String
    public var pixelFormat: String
    public var colorPrimaries: String
    public var transferGamma: String
    public var videoWidth: Int
    public var videoHeight: Int
    public var containerFPS: Double
    public var renderedFPS: Double
    public var droppedFrames: Int64
    public var videoBitrateMbps: Double
    public var cacheDurationSec: Double
    public var cacheBytesMB: Double
    public var edrHeadroomRatio: Double
    public var estimatedPeakNits: Int

    public init(
        engineName: String = "Native Metal EDR",
        ffmpegLGPLVerified: Bool = true,
        hardwareDecoder: String = "",
        videoCodec: String = "",
        audioCodec: String = "",
        pixelFormat: String = "",
        colorPrimaries: String = "",
        transferGamma: String = "",
        videoWidth: Int = 0,
        videoHeight: Int = 0,
        containerFPS: Double = 0.0,
        renderedFPS: Double = 0.0,
        droppedFrames: Int64 = 0,
        videoBitrateMbps: Double = 0.0,
        cacheDurationSec: Double = 0.0,
        cacheBytesMB: Double = 0.0,
        edrHeadroomRatio: Double = 1.0,
        estimatedPeakNits: Int = 1000
    ) {
        self.engineName = engineName
        self.ffmpegLGPLVerified = ffmpegLGPLVerified
        self.hardwareDecoder = hardwareDecoder
        self.videoCodec = videoCodec
        self.audioCodec = audioCodec
        self.pixelFormat = pixelFormat
        self.colorPrimaries = colorPrimaries
        self.transferGamma = transferGamma
        self.videoWidth = videoWidth
        self.videoHeight = videoHeight
        self.containerFPS = containerFPS
        self.renderedFPS = renderedFPS
        self.droppedFrames = droppedFrames
        self.videoBitrateMbps = videoBitrateMbps
        self.cacheDurationSec = cacheDurationSec
        self.cacheBytesMB = cacheBytesMB
        self.edrHeadroomRatio = edrHeadroomRatio
        self.estimatedPeakNits = estimatedPeakNits
    }

    public var isHDRContent: Bool {
        let g = transferGamma.lowercased()
        return g.contains("pq")
            || g.contains("smpte2084")
            || g.contains("st2084")
            || g.contains("st-2084")
            || g.contains("2084")
            || g.contains("hlg")
            || g.contains("arib-std-b67")
            || g.contains("std-b67")
            || g.contains("dolby")
    }
}

public struct FramaMediaLoadRequest: Sendable {
    public let streamURL: URL
    public let httpHeaders: [String: String]
    public let startPositionSec: Double
    public let externalSubtitles: [(label: String, language: String?, url: URL)]
    public let containerHint: String?
    public let toneMappingMode: FramaToneMappingMode
    public let aspectMode: FramaAspectMode
    public let enableAssLibass: Bool
    public let subtitleScale: Double

    public init(
        streamURL: URL,
        httpHeaders: [String: String] = [:],
        startPositionSec: Double = 0,
        externalSubtitles: [(label: String, language: String?, url: URL)] = [],
        containerHint: String? = nil,
        toneMappingMode: FramaToneMappingMode = .edr,
        aspectMode: FramaAspectMode = .fit,
        enableAssLibass: Bool = true,
        subtitleScale: Double = 1.0
    ) {
        self.streamURL = streamURL
        self.httpHeaders = httpHeaders
        self.startPositionSec = max(0, startPositionSec)
        self.externalSubtitles = externalSubtitles
        self.containerHint = containerHint
        self.toneMappingMode = toneMappingMode
        self.aspectMode = aspectMode
        self.enableAssLibass = enableAssLibass
        self.subtitleScale = subtitleScale
    }
}

public struct FramaChapterMarker: Identifiable, Equatable, Sendable {
    public let id: Int
    public let title: String
    public let timeSec: Double

    public init(id: Int, title: String, timeSec: Double) {
        self.id = id
        self.title = title
        self.timeSec = max(0, timeSec)
    }
}

/// Decoded graphical bitmap subtitle cue (e.g. Blu-ray PGS / DVD VobSub / DVB) rendered over the video stage.
public struct FramaSubtitleBitmapCue: Equatable {
    public let id: UInt64
    public let cgImage: CGImage
    public let normalizedRect: CGRect

    public init(id: UInt64, cgImage: CGImage, normalizedRect: CGRect) {
        self.id = id
        self.cgImage = cgImage
        self.normalizedRect = normalizedRect
    }

    public static func == (lhs: FramaSubtitleBitmapCue, rhs: FramaSubtitleBitmapCue) -> Bool {
        lhs.id == rhs.id && lhs.normalizedRect == rhs.normalizedRect
    }
}

/// Canonical BCP-47 / ISO-639-1 / ISO-639-2 / title-keyword language family matcher (`[A8-P1-03]`),
/// unifying macOS `libmpv` MKV codes (`chi`/`zho`/`zh`/`chs`/`eng`/`jpn`) and iOS `AVFoundation`
/// BCP-47 tags (`zh-Hans`/`zh-Hant`/`zh-HK`/`en-US`/`ja-JP`).
public enum FramaLanguageMatcher {
    public static func matches(
        trackLanguage: String?,
        trackTitle: String = "",
        preferredCode: String
    ) -> Bool {
        let pref = preferredCode
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "_", with: "-")
        guard !pref.isEmpty, pref != "off" else { return false }

        let lang = (trackLanguage ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "_", with: "-")
        let titleLower = trackTitle.lowercased()

        let isTraditionalExplicit = lang.contains("hant")
            || lang == "zht"
            || lang == "cht"
            || lang.hasPrefix("zh-tw")
            || lang.hasPrefix("zh-mo")
            || titleLower.contains("繁")
            || titleLower.contains("cht")
            || titleLower.contains("traditional")

        let isCantoneseExplicit = lang == "yue"
            || lang.hasPrefix("yue-")
            || lang.contains("cantonese")
            || titleLower.contains("粤")
            || titleLower.contains("cantonese")

        switch pref {
        case "chi", "zho", "zh", "zh-hans", "zh-cn", "chs":
            if isCantoneseExplicit { return false }
            if isTraditionalExplicit && !titleLower.contains("简") && !lang.contains("hans") {
                return false
            }
            let chineseLangCodes: Set<String> = ["chi", "zho", "zh", "chs", "cmn", "zh-cn", "zh-sg", "zh-hans"]
            if chineseLangCodes.contains(lang) || lang.hasPrefix("zh-hans") || lang.hasPrefix("cmn-") {
                return true
            }
            return titleLower.contains("简")
                || titleLower.contains("国语")
                || titleLower.contains("普通话")
                || titleLower.contains("中文")
                || titleLower.contains("chs")
                || titleLower.contains("simplified")

        case "zht", "zh-hant", "zh-tw", "cht":
            if isTraditionalExplicit || lang.hasPrefix("zh-hk") {
                return true
            }
            return false

        case "yue":
            if isCantoneseExplicit { return true }
            if lang.hasPrefix("zh-hk") && (titleLower.contains("港") || !titleLower.contains("字幕")) {
                return true
            }
            return false

        case "eng", "en":
            if lang == "eng" || lang == "en" || lang.hasPrefix("en-") {
                return true
            }
            return titleLower.contains("english") || titleLower.contains("英语") || titleLower.contains("英文")

        case "jpn", "ja":
            if lang == "jpn" || lang == "ja" || lang.hasPrefix("ja-") {
                return true
            }
            return titleLower.contains("japanese") || titleLower.contains("日语") || titleLower.contains("日文")

        default:
            if !lang.isEmpty && (lang == pref || lang.hasPrefix("\(pref)-") || pref.hasPrefix("\(lang)-")) {
                return true
            }
            return false
        }
    }
}
