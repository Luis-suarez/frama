package io.github.luissuarez.frama.domain

import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.SubtitleAppearance

private const val SENSITIVE_KEY_GROUP =
    "api_key|access_token|x-emby-token|x-plex-token|authx|token|password|pw|sig|signature|sign|key|secret|policy|expires|ossaccesskeyid|x-amz-signature|x-amz-credential|x-amz-security-token"

private val SENSITIVE_DOUBLE_QUOTED_REGEX = Regex(
    pattern = "(?i)($SENSITIVE_KEY_GROUP)=\"([^\"\\r\\n]*)(\"?)",
)
private val SENSITIVE_SINGLE_QUOTED_REGEX = Regex(
    pattern = "(?i)($SENSITIVE_KEY_GROUP)='([^'\\r\\n]*)('?)",
)
private val SENSITIVE_QUERY_REGEX = Regex(
    pattern = "(?i)($SENSITIVE_KEY_GROUP)=([^&\\s\"'\\)\\],}]+)",
)
private val SENSITIVE_PAIR_PATH_REGEX = Regex(
    pattern = "(?i)/pair/([0-9a-zA-Z_-]+)",
)
private val SENSITIVE_RELAY_PATH_REGEX = Regex(
    pattern = "(?i)/r/([0-9a-zA-Z_-]{16,})",
)
private val SENSITIVE_USERINFO_REGEX = Regex(
    pattern = "(?i)(https?://)([^/\\s#?\"<>]+)@",
)

/**
 * Redact sensitive userinfo, query/header/path credentials from URLs or error text before logs/toString().
 */
fun redactSensitiveText(raw: String): String {
    val userinfoCleaned = SENSITIVE_USERINFO_REGEX.replace(raw) { m -> "${m.groupValues[1]}REDACTED@" }
    val pairCleaned = SENSITIVE_PAIR_PATH_REGEX.replace(userinfoCleaned, "/pair/REDACTED")
    val relayCleaned = SENSITIVE_RELAY_PATH_REGEX.replace(pairCleaned, "/r/REDACTED")
    val doubleQuotedCleaned = SENSITIVE_DOUBLE_QUOTED_REGEX.replace(relayCleaned) { m ->
        "${m.groupValues[1]}=\"REDACTED${m.groupValues[3]}"
    }
    val singleQuotedCleaned = SENSITIVE_SINGLE_QUOTED_REGEX.replace(doubleQuotedCleaned) { m ->
        "${m.groupValues[1]}='REDACTED${m.groupValues[3]}"
    }
    return SENSITIVE_QUERY_REGEX.replace(singleQuotedCleaned) { m -> "${m.groupValues[1]}=REDACTED" }
}

/**
 * Origin-only URL redaction for playback/subtitle debug `toString()`: keeps only scheme + host[:port]
 * and strips userinfo, path tokens, relay grants, and arbitrary CDN signature parameters.
 */
fun redactUrlOriginOnly(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    val schemeSep = trimmed.indexOf("://")
    if (schemeSep <= 0) return "<invalid-url-redacted>"
    val scheme = trimmed.substring(0, schemeSep).lowercase()
    if (scheme != "http" && scheme != "https") return "<invalid-url-redacted>"
    val afterScheme = trimmed.substring(schemeSep + 3)
    val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
        if (it < 0) afterScheme.length else it
    }
    val rawAuthority = afterScheme.substring(0, authorityEnd)
    if (rawAuthority.isEmpty() || rawAuthority.any { it.isWhitespace() }) {
        return "<invalid-url-redacted>"
    }
    val hostPort = rawAuthority.substringAfterLast('@')
    if (hostPort.isEmpty()) return "<invalid-url-redacted>"
    return "$scheme://$hostPort/<redacted>"
}

data class ParsedHttpProxy(
    val host: String,
    val port: Int,
) {
    val normalizedUrl: String
        get() = if (host.contains(':') && !host.startsWith('[')) {
            "http://[$host]:$port"
        } else {
            "http://$host:$port"
        }
}

/**
 * Parse and strictly validate a Phase-1 passwordless HTTP proxy URL (`http://host:port` or
 * bare `host:port`, including bracketed IPv6 `[::1]:7890`).
 * Returns `null` when empty or invalid (rejects non-HTTP schemes, `user:pass@`, paths, queries,
 * fragments, control/whitespace characters, and missing or out-of-range ports).
 */
fun parsePasswordlessHttpProxyUrl(raw: String?): ParsedHttpProxy? {
    if (raw == null) return null
    if (raw.any { it.code < 0x20 || it.code == 0x7F }) return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.any { it.isWhitespace() }) return null
    if (trimmed.contains('@')) return null

    val authorityAndRest = if (trimmed.contains("://")) {
        val schemeEnd = trimmed.indexOf("://")
        val scheme = trimmed.substring(0, schemeEnd)
        if (!scheme.equals("http", ignoreCase = true)) return null
        trimmed.substring(schemeEnd + 3)
    } else {
        trimmed
    }

    val cleaned = authorityAndRest.trimEnd('/')
    if (cleaned.isEmpty() || cleaned.any { it == '/' || it == '?' || it == '#' }) return null

    val host: String
    val portStr: String
    if (cleaned.startsWith('[')) {
        val closeBracket = cleaned.indexOf(']')
        if (closeBracket <= 1 || closeBracket + 1 >= cleaned.length || cleaned[closeBracket + 1] != ':') {
            return null
        }
        host = cleaned.substring(1, closeBracket).lowercase()
        portStr = cleaned.substring(closeBracket + 2)
    } else {
        val colon = cleaned.lastIndexOf(':')
        if (colon <= 0 || colon != cleaned.indexOf(':')) return null
        host = cleaned.substring(0, colon).lowercase()
        portStr = cleaned.substring(colon + 1)
    }

    if (host.isEmpty() || portStr.isEmpty() || !portStr.all { it in '0'..'9' }) return null
    val port = portStr.toIntOrNull() ?: return null
    if (port !in 1..65_535) return null
    return ParsedHttpProxy(host = host, port = port)
}

fun normalizePasswordlessHttpProxyUrl(raw: String?): String? =
    parsePasswordlessHttpProxyUrl(raw)?.normalizedUrl

enum class ServerKind(
    val storageKey: String,
    val displayLabel: String,
    val shortBadge: String,
    val urlHint: String,
) {
    EMBY(
        storageKey = "emby",
        displayLabel = "Emby",
        shortBadge = "Emby",
        urlHint = "https://cinema.home.example:8920",
    ),
    JELLYFIN(
        storageKey = "jellyfin",
        displayLabel = "Jellyfin",
        shortBadge = "Jellyfin",
        urlHint = "http://nas.home.example:8096",
    ),
    PLEX(
        storageKey = "plex",
        displayLabel = "Plex",
        shortBadge = "Plex",
        urlHint = "http://nas.home.example:32400",
    ),
    FNOS(
        storageKey = "fnos",
        displayLabel = "飞牛影视",
        shortBadge = "飞牛",
        urlHint = "http://nas.home.example:5666",
    ),
    ;

    companion object {
        fun fromStorageKey(raw: String?): ServerKind = when (raw?.trim()?.lowercase()) {
            "jellyfin" -> JELLYFIN
            "plex" -> PLEX
            "fnos", "feiniu", "trim" -> FNOS
            else -> EMBY
        }
    }

    fun defaultCapabilities(): BackendCapabilities = when (this) {
        EMBY, JELLYFIN -> BackendCapabilities(
            supportsPasswordLogin = true,
            supportsPinAuth = false,
            supportsMultiEndpointProbe = true,
            supportsFavoritesShelf = true,
            supportsFavoriteFilter = true,
            supportsBoxsetFilter = true,
            supportsPersonCredits = true,
            supportsYearFilter = true,
            supportsUnplayedFilter = true,
            supportsChaptersSkip = true,
            supportsExternalSubtitles = true,
            supportsMultiVersionSources = true,
            supportsFavoriteToggle = true,
            supportsPlayedToggle = true,
            supportsRemoteSubtitleSearch = true,
        )
        PLEX -> BackendCapabilities(
            supportsPasswordLogin = false,
            supportsPinAuth = true,
            supportsMultiEndpointProbe = true,
            supportsFavoritesShelf = false,
            supportsFavoriteFilter = false,
            supportsBoxsetFilter = false,
            supportsPersonCredits = true,
            supportsYearFilter = true,
            supportsUnplayedFilter = true,
            supportsChaptersSkip = true,
            supportsExternalSubtitles = true,
            supportsMultiVersionSources = true,
            supportsFavoriteToggle = false,
            supportsPlayedToggle = true,
            supportsRemoteSubtitleSearch = false,
        )
        FNOS -> BackendCapabilities(
            supportsPasswordLogin = true,
            supportsPinAuth = false,
            supportsMultiEndpointProbe = true,
            supportsFavoritesShelf = true,
            supportsFavoriteFilter = true,
            supportsBoxsetFilter = false,
            supportsPersonCredits = true,
            supportsYearFilter = true,
            supportsUnplayedFilter = true,
            supportsChaptersSkip = false,
            supportsExternalSubtitles = true,
            supportsMultiVersionSources = true,
            supportsFavoriteToggle = true,
            supportsPlayedToggle = true,
            supportsRemoteSubtitleSearch = false,
        )
    }
}

/**
 * Explicit 4-layer capability contract per media server backend, mirrored from Rust Core's
 * `get_backend_capabilities(server_kind)` so UI never advertises unsupported actions.
 */
data class BackendCapabilities(
    val supportsPasswordLogin: Boolean = true,
    val supportsPinAuth: Boolean = false,
    val supportsMultiEndpointProbe: Boolean = true,
    val supportsFavoritesShelf: Boolean = true,
    val supportsFavoriteFilter: Boolean = true,
    val supportsBoxsetFilter: Boolean = true,
    val supportsPersonCredits: Boolean = true,
    val supportsYearFilter: Boolean = true,
    val supportsUnplayedFilter: Boolean = true,
    val supportsChaptersSkip: Boolean = true,
    val supportsExternalSubtitles: Boolean = true,
    val supportsMultiVersionSources: Boolean = true,
    val supportsFavoriteToggle: Boolean = true,
    val supportsPlayedToggle: Boolean = true,
    val supportsRemoteSubtitleSearch: Boolean = false,
)

data class RemoteSubtitleCandidate(
    val id: String,
    val name: String,
    val providerName: String? = null,
    val format: String? = null,
    val language: String? = null,
    val downloadCount: Long? = null,
    val communityRating: Float? = null,
    val isHashMatch: Boolean = false,
)

data class PlexPinInfo(
    val pinId: Long,
    val code: String,
    val authUrl: String,
    val expiresInSecs: Long,
)

data class DeviceMetadata(
    val clientName: String = "Frama",
    val deviceName: String,
    val deviceId: String,
    val appVersion: String,
)

data class ServerPublicInfo(
    val serverKind: ServerKind = ServerKind.EMBY,
    val serverId: String,
    val serverName: String,
    val version: String,
    val normalizedUrl: String,
)

data class ServerLoginRequest(
    val serverKind: ServerKind = ServerKind.EMBY,
    val serverUrl: String,
    val username: String,
    val password: String,
    val displayName: String? = null,
    val proxyUrl: String? = null,
) {
    override fun toString(): String =
        "ServerLoginRequest(serverKind=$serverKind, serverUrl=${redactSensitiveText(serverUrl)}, username=$username, password=REDACTED, displayName=$displayName, proxyUrl=${proxyUrl?.let(::redactSensitiveText)})"
}

data class ServerProfile(
    val id: String,
    val serverKind: ServerKind = ServerKind.EMBY,
    val name: String,
    val baseUrl: String,
    val userId: String,
    val username: String,
    val proxyUrl: String? = null,
    val isActive: Boolean,
)

data class ServerAuthContext(
    val serverId: String,
    val originScheme: String,
    val originHost: String,
    val originPort: Int,
    val authHeaderName: String = "X-Emby-Authorization",
    val authorizationHeader: String,
    val secondaryHeaderName: String? = null,
    val secondaryHeaderValue: String? = null,
    val fnosSigningSecret: String? = null,
    val proxyUrl: String? = null,
) {
    override fun toString(): String =
        "ServerAuthContext(serverId=$serverId, origin=$originScheme://$originHost:$originPort, authHeaderName=$authHeaderName, proxyUrl=${proxyUrl?.let(::redactSensitiveText)}, authorizationHeader=REDACTED)"
}

data class PairingSession(
    val pairUrl: String,
    val token: String,
    val port: Int,
    val expiresInSecs: Long,
) {
    override fun toString(): String =
        "PairingSession(pairUrl=${redactSensitiveText(pairUrl)}, port=$port, expiresInSecs=$expiresInSecs)"
}

data class MediaLibraryView(
    val id: String,
    val name: String,
    val collectionType: String?,
    val posterUrl: String?,
)

data class MediaCard(
    val id: String,
    val title: String,
    val subtitle: String?,
    val itemType: String,
    val year: Int?,
    val rating: Float?,
    val posterUrl: String?,
    val backdropUrl: String?,
    val playedPercentage: Double?,
    val resumePositionMs: Long = 0L,
    val durationMs: Long? = null,
    val genres: List<String> = emptyList(),
)

data class HomeSection(
    val id: String,
    val title: String,
    val items: List<MediaCard>,
)

data class HomeData(
    val activeServer: ServerProfile,
    val libraries: List<MediaLibraryView>,
    val resumeItems: List<MediaCard>,
    val favoriteItems: List<MediaCard> = emptyList(),
    val latestSections: List<HomeSection>,
)

data class LibraryQuery(
    val parentId: String,
    val startIndex: Int = 0,
    val limit: Int = 36,
    val sortBy: String? = null,
    val sortOrder: String? = null,
    val includeItemTypes: String? = null,
    val filters: String? = null,
    val minYear: Int? = null,
    val maxYear: Int? = null,
    val genre: String? = null,
)

data class PagedItems(
    val items: List<MediaCard>,
    val totalCount: Int,
    val startIndex: Int,
)

data class MediaSourceSummary(
    val id: String,
    val name: String,
    val container: String?,
    val sizeBytes: Long?,
    val bitrate: Long?,
    val videoBadge: String?,
    val supportsDirectPlay: Boolean,
    val supportsDirectStream: Boolean,
)

data class PersonCredit(
    val id: String,
    val name: String,
    val role: String?,
    val personType: String?,
    val imageUrl: String?,
)

data class ItemDetail(
    val id: String,
    val title: String,
    val itemType: String,
    val overview: String?,
    val year: Int?,
    val rating: Float?,
    val genres: List<String>,
    val posterUrl: String?,
    val backdropUrl: String?,
    val durationMs: Long?,
    val resumePositionMs: Long,
    val playedPercentage: Double?,
    val isPlayed: Boolean = false,
    val isFavorite: Boolean = false,
    val seriesId: String?,
    val seasonId: String?,
    val mediaSources: List<MediaSourceSummary>,
    val preferredMediaSourceId: String? = null,
    val people: List<PersonCredit> = emptyList(),
)

data class SeasonInfo(
    val id: String,
    val title: String,
    val seasonNumber: Int?,
    val posterUrl: String?,
)

data class EpisodeItem(
    val id: String,
    val title: String,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val overview: String?,
    val posterUrl: String?,
    val durationMs: Long?,
    val resumePositionMs: Long,
    val playedPercentage: Double?,
)

data class StreamTrackMetadata(
    val embyIndex: Int,
    val streamType: String,
    val label: String,
    val language: String?,
    val codec: String?,
    val channels: Int?,
    val isDefault: Boolean,
    val isForced: Boolean,
    val isExternal: Boolean,
)

data class PlaybackSelectionMemoryInput(
    val itemId: String,
    val seriesId: String? = null,
    val updateMediaSource: Boolean = false,
    val mediaSourceId: String? = null,
    val mediaSourceName: String? = null,
    val mediaSourceBadge: String? = null,
    val updateAudio: Boolean = false,
    val audioLanguage: String? = null,
    val audioLabel: String? = null,
    val audioCodec: String? = null,
    val audioTrackIndex: Int? = null,
    val updateSubtitle: Boolean = false,
    val subtitleMode: String? = null,
    val subtitleLanguage: String? = null,
    val subtitleLabel: String? = null,
    val subtitleCodec: String? = null,
    val subtitleTrackIndex: Int? = null,
    val subtitleExternalId: String? = null,
)

data class RememberedTrackSelection(
    val exactSourceMatch: Boolean = false,
    val audioLanguage: String? = null,
    val audioLabel: String? = null,
    val audioCodec: String? = null,
    val audioTrackIndex: Int? = null,
    val subtitleMode: String? = null,
    val subtitleLanguage: String? = null,
    val subtitleLabel: String? = null,
    val subtitleCodec: String? = null,
    val subtitleTrackIndex: Int? = null,
    val subtitleExternalId: String? = null,
)

enum class PlaybackEventKind {
    START,
    PROGRESS,
    PAUSED,
    SEEKED,
    STOPPED,
}

data class PlaybackEventInput(
    val itemId: String,
    val mediaSourceId: String,
    val playSessionId: String,
    val kind: PlaybackEventKind,
    val positionMs: Long,
    val isPaused: Boolean,
    val serverId: String? = null,
    val clientSessionId: String? = null,
)

enum class PlaybackReportResult {
    SENT,
    THROTTLED,
    QUEUED_OFFLINE,
    IGNORED_DUPLICATE,
}

data class FlushOfflineResult(
    val sentCount: Int,
    val droppedCount: Int,
    val remainingCount: Int,
    val authFailed: Boolean,
)

data class AppPreferences(
    val defaultBufferPreset: BufferPreset = BufferPreset.STANDARD_LOW_RAM,
    val autoPlayNextEpisode: Boolean = true,
    val autoSkipIntro: Boolean = false,
    val subtitleAppearance: SubtitleAppearance = SubtitleAppearance(),
    val enableAssLibass: Boolean = true,
    val enableLocalMediaRelay: Boolean = true,
    val enableAutoFrameRate: Boolean = false,
    val updateSourceUrl: String? = null,
    val autoCheckUpdate: Boolean = true,
)

data class EpisodePlaybackContext(
    val seriesId: String? = null,
    val seasonId: String? = null,
    val seasonEpisodes: List<EpisodeItem> = emptyList(),
    val nextEpisode: EpisodeItem? = null,
)

data class ServerEndpoint(
    val id: Long,
    val serverId: String,
    val label: String,
    val baseUrl: String,
    val lastLatencyMs: Long?,
    val isActiveUrl: Boolean,
)

data class EndpointProbeResult(
    val label: String,
    val baseUrl: String,
    val reachable: Boolean,
    val latencyMs: Long?,
    val serverIdMatched: Boolean,
    val errorDetail: String?,
)

data class AppUpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
    val releaseUrl: String,
    val apkDownloadUrl: String? = null,
    val apkSha256: String? = null,
    val apkSizeBytes: Long? = null,
    val notesPreview: String? = null,
    val sourceLabel: String = "官方加速源 (Tokyo)",
    val isDismissed: Boolean = false,
) {
    override fun toString(): String =
        "AppUpdateInfo(currentVersion=$currentVersion, latestVersion=$latestVersion, hasUpdate=$hasUpdate, isDismissed=$isDismissed, sourceLabel=$sourceLabel, apkDownloadUrl=${apkDownloadUrl?.let(::redactSensitiveText)})"
}

sealed class FramaError(override val message: String) : Exception(message) {
    class InvalidInput(detail: String) : FramaError(redactSensitiveText(detail))
    class Network(detail: String) : FramaError(redactSensitiveText(detail))
    class AuthFailed(detail: String) : FramaError(redactSensitiveText(detail))
    object NoActiveServer : FramaError("尚未配置影视服务器")
    class Storage(detail: String) : FramaError(redactSensitiveText(detail))
    class Pairing(detail: String) : FramaError(redactSensitiveText(detail))
    class UnsupportedMedia(detail: String) : FramaError(redactSensitiveText(detail))
}

data class UserProfile(
    val id: String,
    val name: String,
    val isActive: Boolean,
)

data class ImportedServerHint(
    val serverKind: ServerKind,
    val name: String,
    val baseUrl: String,
    val username: String,
    val proxyUrl: String? = null,
    val endpointUrls: List<String> = emptyList(),
) {
    override fun toString(): String =
        "ImportedServerHint(serverKind=$serverKind, name=$name, baseUrl=${redactSensitiveText(baseUrl)}, username=$username, proxyUrl=${proxyUrl?.let(::redactSensitiveText)}, endpoints=${endpointUrls.size})"
}

data class ConfigImportReport(
    val sourceProfileName: String,
    val preferencesApplied: Boolean,
    val mergedRouteCount: Int,
    val pendingServers: List<ImportedServerHint> = emptyList(),
)
