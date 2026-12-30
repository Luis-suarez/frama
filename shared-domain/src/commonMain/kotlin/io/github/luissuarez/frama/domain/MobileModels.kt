package io.github.luissuarez.frama.domain

/**
 * Pure Kotlin domain models & deterministic guards shared by Android Mobile (and future clients).
 * Strictly zero Compose / Android SDK / UniFFI dependencies.
 */
data class PlexDiscoveredServer(
    val name: String,
    val machineIdentifier: String,
    val preferredUri: String,
    val isLocal: Boolean,
)

data class MobileConfigImportReport(
    val sourceProfileName: String,
    val preferencesApplied: Boolean,
    val mergedRouteCount: Int,
    val strippedTvProxyCount: Int,
    val pendingServers: List<ImportedServerHint> = emptyList(),
)

enum class CellularQualityTier(
    val storageKey: String,
    val label: String,
    val description: String,
    val maxBitrateBps: Long?,
) {
    ORIGINAL(
        storageKey = "original",
        label = "原画直出",
        description = "不限码率，保持最高画质",
        maxBitrateBps = null,
    ),
    P1080_8M(
        storageKey = "1080p",
        label = "1080p · 8 Mbps",
        description = "清晰均衡，推荐 5G 使用",
        maxBitrateBps = 8_000_000L,
    ),
    P720_3M(
        storageKey = "720p",
        label = "720p · 3 Mbps",
        description = "省流流畅，适合高铁弱网",
        maxBitrateBps = 3_000_000L,
    ),
    ;

    companion object {
        fun fromStorageKey(raw: String?): CellularQualityTier = when (raw?.trim()?.lowercase()) {
            ORIGINAL.storageKey -> ORIGINAL
            P720_3M.storageKey -> P720_3M
            else -> P1080_8M // Safe 5G data-saver default on fresh install
        }
    }
}

enum class VideoAspectMode(
    val storageKey: String,
    val label: String,
) {
    FIT("fit", "原始比例"),
    FILL("fill", "铺满去黑边"),
    RATIO_16_9("16_9", "16:9 宽银幕"),
    ;

    companion object {
        fun fromStorageKey(raw: String?): VideoAspectMode = when (raw?.trim()?.lowercase()) {
            FILL.storageKey -> FILL
            RATIO_16_9.storageKey -> RATIO_16_9
            else -> FIT
        }
    }
}

enum class SleepTimerPreset(
    val id: String,
    val label: String,
    val shortLabel: String,
    val durationMinutes: Int?,
    val stopAtEpisodeEnd: Boolean = false,
) {
    OFF("off", "关闭", "定时", null),
    MIN_15("15m", "15 分钟", "15m", 15),
    MIN_30("30m", "30 分钟", "30m", 30),
    MIN_60("60m", "60 分钟", "60m", 60),
    END_OF_EPISODE("end", "播完本集", "播完", null, stopAtEpisodeEnd = true),
}

enum class OfflineDownloadStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
}

data class OfflineSubtitleEntry(
    val localFilePath: String,
    val label: String,
    val language: String = "und",
    val format: String = "SRT",
)

data class OfflineDownloadRecord(
    val key: String,
    val profileId: String,
    val serverId: String,
    val itemId: String,
    val episodeId: String?,
    val mediaSourceId: String,
    val mediaSourceName: String? = null,
    val title: String,
    val subtitle: String?,
    val posterUrl: String?,
    val localFilePath: String,
    val localSubtitlePaths: List<String> = emptyList(),
    val localSubtitleEntries: List<OfflineSubtitleEntry> = emptyList(),
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val durationMs: Long? = null,
    val lastPositionMs: Long = 0L,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val introStartMs: Long? = null,
    val introEndMs: Long? = null,
    val outroStartMs: Long? = null,
    val outroEndMs: Long? = null,
    val videoBadge: String? = null,
    val status: OfflineDownloadStatus = OfflineDownloadStatus.QUEUED,
    val pausedByWifiPolicy: Boolean = false,
    val errorMessage: String? = null,
    val createdAtMs: Long = 0L,
    val completedAtMs: Long? = null,
    val lastPlayedAtMs: Long = 0L,
    val cloudCompletedBaseline: Boolean = false,
) {
    val progressFraction: Float
        get() {
            val total = totalBytes ?: return if (status == OfflineDownloadStatus.COMPLETED) 1f else 0f
            if (total <= 0L) return if (status == OfflineDownloadStatus.COMPLETED) 1f else 0f
            return (downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        }
}

data class LocalSubtitleAttachment(
    val id: String,
    val scopeKey: String,
    val label: String,
    val format: String,
    val mimeType: String,
    val localFilePath: String,
    val addedAtMs: Long,
)

data class LanDiscoveredServer(
    val id: String,
    val name: String,
    val serverKind: ServerKind,
    val url: String,
    val hostIp: String,
    val port: Int,
    val discoverySource: String,
) {
    override fun toString(): String =
        "LanDiscoveredServer(id=$id, name=$name, serverKind=$serverKind, url=${redactUrlOriginOnly(url)}, source=$discoverySource)"
}

data class ParsedClipboardServer(
    val serverKind: ServerKind,
    val serverUrl: String,
    val username: String?,
    val displayNameHint: String?,
    val password: String? = null,
) {
    override fun toString(): String =
        "ParsedClipboardServer(serverKind=$serverKind, serverUrl=${redactUrlOriginOnly(serverUrl)}, username=$username, hasPassword=${!password.isNullOrEmpty()}, displayNameHint=$displayNameHint)"
}

enum class SkipCueKind {
    INTRO,
    OUTRO_NEXT,
}

data class SkipCueState(
    val kind: SkipCueKind,
    val label: String,
    val targetPositionMs: Long,
)

data class WatchedRestoreSnapshot(
    val itemId: String,
    val previousResumeMs: Long,
    val previousPlayedPercentage: Double?,
)

/**
 * Deterministic isolation key for offline downloads:
 * strictly isolates by `(profileId, serverId, itemId, episodeId)` so Kids Mode and Personal Space
 * or different servers never collide or leak cached media.
 */
fun offlineIsolationKey(
    profileId: String,
    serverId: String,
    itemId: String,
    episodeId: String? = null,
): String {
    val cleanEp = episodeId?.trim()?.takeIf { it.isNotEmpty() } ?: "-"
    return "${profileId.trim()}::${serverId.trim()}::${itemId.trim()}::$cleanEp"
}

/**
 * Deterministic 5-part isolation key for imported local / mounted external subtitles:
 * strictly isolated by `profileId + serverId + itemId + episodeId + sourceId`.
 */
fun subtitleIsolationKey(
    profileId: String,
    serverId: String,
    itemId: String,
    episodeId: String?,
    sourceId: String,
): String {
    val cleanEp = episodeId?.trim()?.takeIf { it.isNotEmpty() } ?: "-"
    return "${profileId.trim()}::${serverId.trim()}::${itemId.trim()}::$cleanEp::${sourceId.trim()}"
}

/**
 * Strict half-open `[introStartMs, introEndMs)` intro skip window guard + outro next-episode cue.
 * Guarantees target seek position never exceeds `durationMs - 1_000L` (zero overshoot).
 */
fun computeSkipCueState(
    positionMs: Long,
    durationMs: Long,
    introStartMs: Long?,
    introEndMs: Long?,
    outroStartMs: Long?,
    hasNextEpisode: Boolean,
): SkipCueState? {
    val safeDuration = durationMs.coerceAtLeast(0L)
    if (introStartMs != null && introEndMs != null && introEndMs > introStartMs) {
        val safeEnd = if (safeDuration > 2_000L) {
            introEndMs.coerceAtMost(safeDuration - 1_000L)
        } else {
            introEndMs
        }
        if (safeEnd > introStartMs && positionMs >= introStartMs && positionMs < safeEnd) {
            return SkipCueState(
                kind = SkipCueKind.INTRO,
                label = "跳过片头",
                targetPositionMs = safeEnd,
            )
        }
    }
    if (hasNextEpisode && outroStartMs != null && safeDuration > 0L &&
        outroStartMs in 1L until safeDuration && positionMs >= outroStartMs
    ) {
        return SkipCueState(
            kind = SkipCueKind.OUTRO_NEXT,
            label = "立即播放下一集",
            targetPositionMs = safeDuration,
        )
    }
    return null
}

/**
 * Validate whether a resolved numeric IPv4/IPv6 address strictly belongs to RFC1918 LAN or
 * RFC6598 CGNAT (`100.64.0.0/10`) private space (rejects public IPs, loopback `127.0.0.0/8`,
 * link-local `169.254.0.0/16` metadata range, Alibaba Cloud metadata `100.100.100.200`, and
 * unspecified `0.0.0.0`) to prevent malicious public Wi-Fi UDP 7359 / mDNS / LAN OTA spoofing.
 */
fun isAllowedPrivateLanIp(rawIp: String): Boolean {
    val clean = rawIp.trim().trim('[', ']').substringBefore('%').lowercase()
    if (clean.isEmpty()) return false

    // Strict canonical decimal IPv4 literal check (rejects leading zeros such as `010.0.0.1`
    // which POSIX parsers may reinterpret in octal as public `8.0.0.1`).
    val v4Parts = clean.split('.')
    if (v4Parts.size == 4 && v4Parts.all { p ->
            p.isNotEmpty() && p.all(Char::isDigit) && !(p.length > 1 && p.startsWith('0'))
        }
    ) {
        val octets = v4Parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        val c = octets[2]
        val d = octets[3]
        // Reject Alibaba Cloud metadata endpoint inside RFC6598 CGNAT space (parity with Rust client.rs)
        if (a == 100 && b == 100 && c == 100 && d == 200) return false
        return when {
            a == 10 -> true
            a == 172 && b in 16..31 -> true
            a == 192 && b == 168 -> true
            a == 100 && b in 64..127 -> true // RFC6598 CGNAT / Tailscale
            else -> false
        }
    }

    // Full 16-byte IPv6 ULA (`fc00::/7`) validation — rejects malformed IPv6 syntax, loopback `::1`,
    // unspecified `::`, link-local `fe80::/10`, global unicast, and AWS IMDSv2 `fd00:ec2::254`.
    if (':' in clean) {
        val bytes = parseStrictIpv6Bytes(clean) ?: return false
        val firstByte = bytes[0].toInt() and 0xFF
        if ((firstByte and 0xFE) != 0xFC) return false
        val isAwsImdsV6 = bytes[0] == 0xFD.toByte() &&
            bytes[1] == 0x00.toByte() &&
            bytes[2] == 0x0E.toByte() &&
            bytes[3] == 0xC2.toByte() &&
            (4..13).all { bytes[it] == 0.toByte() } &&
            bytes[14] == 0x02.toByte() &&
            bytes[15] == 0x54.toByte()
        return !isAwsImdsV6
    }

    return false
}

private fun parseStrictIpv6Bytes(raw: String): ByteArray? {
    var work = raw
    val lastColon = work.lastIndexOf(':')
    if (lastColon >= 0 && '.' in work.substring(lastColon + 1)) {
        val tail = work.substring(lastColon + 1).split('.')
        if (tail.size != 4 || tail.any { p ->
                p.isEmpty() || !p.all(Char::isDigit) || (p.length > 1 && p.startsWith('0'))
            }
        ) {
            return null
        }
        val octets = tail.map { it.toIntOrNull() ?: return null }
        if (octets.any { it !in 0..255 }) return null
        val hi = (octets[0] shl 8) or octets[1]
        val lo = (octets[2] shl 8) or octets[3]
        work = work.substring(0, lastColon + 1) + hi.toString(16) + ":" + lo.toString(16)
    }
    val doubleColonParts = work.split("::")
    if (doubleColonParts.size > 2) return null
    val left = if (doubleColonParts[0].isEmpty()) emptyList() else doubleColonParts[0].split(':')
    val right = if (doubleColonParts.size == 2 && doubleColonParts[1].isNotEmpty()) {
        doubleColonParts[1].split(':')
    } else {
        emptyList()
    }
    val totalExplicit = left.size + right.size
    if (doubleColonParts.size == 1 && totalExplicit != 8) return null
    if (doubleColonParts.size == 2 && totalExplicit > 7) return null
    val hextets = IntArray(8)
    var idx = 0
    for (part in left) {
        if (part.isEmpty() || part.length > 4) return null
        hextets[idx++] = part.toIntOrNull(16) ?: return null
    }
    idx += (8 - totalExplicit)
    for (part in right) {
        if (part.isEmpty() || part.length > 4) return null
        hextets[idx++] = part.toIntOrNull(16) ?: return null
    }
    val out = ByteArray(16)
    for (i in 0 until 8) {
        out[i * 2] = ((hextets[i] ushr 8) and 0xFF).toByte()
        out[i * 2 + 1] = (hextets[i] and 0xFF).toByte()
    }
    return out
}

private val CLIPBOARD_URL_REGEX = Regex(
    "https?://[^\\s\"'<>\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef]+",
    RegexOption.IGNORE_CASE,
)
private val CLIPBOARD_BARE_HOST_PORT_REGEX = Regex(
    "(?:^|[\\s,;，；(（:=：\\[【“‘「『《\\u4e00-\\u9fff])((?:\\[[0-9a-fA-F:]+\\](?::\\d{2,5})?|(?:(?:\\d{1,3}\\.){3}\\d{1,3}|[a-zA-Z0-9-]+(?:\\.[a-zA-Z0-9-]+)+):\\d{2,5})(?:/[^\\s\"'<>\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef]*)?)",
)
private val CLIPBOARD_USER_REGEX = Regex(
    "(?:账号|账户|用户名|user(?:name)?)\\s*[:=：]\\s*([^\\s,，;；\\n]{1,48})",
    RegexOption.IGNORE_CASE,
)
private val CLIPBOARD_PASS_REGEX = Regex(
    "(?:密码|口令|pass(?:word)?|pwd)\\s*[:=：]\\s*([^\\s,，;；\\n]{1,96})",
    RegexOption.IGNORE_CASE,
)

private fun trimClipboardUrlTrailingPunctuation(raw: String): String {
    var s = raw
    while (s.isNotEmpty()) {
        val last = s.last()
        val shouldTrim = when (last) {
            ',', ';', '.', '，', '。', '；', '、', '）', '】', '》', '”', '’', '」', '』', '"', '\'' -> true
            ')' -> s.count { it == ')' } > s.count { it == '(' }
            ']' -> s.count { it == ']' } > s.count { it == '[' }
            else -> false
        }
        if (!shouldTrim) break
        s = s.dropLast(1)
    }
    return s
}

/**
 * Smart clipboard parser for native Add-Server sheet: extracts media server URL, guesses protocol
 * (Emby / Jellyfin / Plex / fnOS), and extracts optional username/password. Supports explicit
 * `http(s)://` URLs (including portless IPv6 literals like `https://[2001:db8::10]`) as well as
 * bare `host:port` / `IPv4:port` / `[IPv6]:port` / portless `[IPv6]` addresses even when prefixed
 * directly by Chinese labels (`地址：192.168.1.10:8096`) or wrapped in CJK punctuation. When the
 * clipboard URL embeds credentials (`http://user:pass@host:port`), userinfo is cleanly stripped
 * from `serverUrl` and moved into `username` / `password` so credentials never leak into URL fields or logs.
 */
fun parseClipboardServerText(raw: String?): ParsedClipboardServer? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val rawUrl = CLIPBOARD_URL_REGEX.find(text)?.value?.let(::trimClipboardUrlTrailingPunctuation)
        ?: CLIPBOARD_BARE_HOST_PORT_REGEX.find(text)?.groupValues?.getOrNull(1)
            ?.let(::trimClipboardUrlTrailingPunctuation)
            ?.let { bare ->
                val authority = bare.substringBefore('/')
                val port = if (authority.startsWith("[")) {
                    authority.substringAfter(']', "").removePrefix(":").toIntOrNull()
                } else {
                    authority.substringAfterLast(':').toIntOrNull()
                }
                val inferredScheme = if (port == 443 || port == 8920 || port == 5667) "https" else "http"
                "$inferredScheme://$bare"
            }
        ?: return null
    val schemeEnd = rawUrl.indexOf("://")
    if (schemeEnd <= 0) return null
    val scheme = rawUrl.substring(0, schemeEnd).lowercase()
    val afterScheme = rawUrl.substring(schemeEnd + 3)
    val rawAuthority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    if (rawAuthority.isEmpty() || rawAuthority.any { it.isWhitespace() }) {
        return null
    }
    var urlUser: String? = null
    var urlPass: String? = null
    val cleanAuthority = if ('@' in rawAuthority) {
        val userInfo = rawAuthority.substringBeforeLast('@')
        val hostPart = rawAuthority.substringAfterLast('@')
        if (hostPart.isEmpty()) return null
        if (':' in userInfo) {
            urlUser = userInfo.substringBefore(':').trim().takeIf { it.isNotEmpty() }
            urlPass = userInfo.substringAfter(':').takeIf { it.isNotEmpty() }
        } else {
            urlUser = userInfo.trim().takeIf { it.isNotEmpty() }
        }
        hostPart
    } else {
        rawAuthority
    }
    val pathSuffix = afterScheme.substring(rawAuthority.length)
        .substringBefore('?')
        .substringBefore('#')
        .trimEnd('/')
    val normalizedUrl = "$scheme://$cleanAuthority$pathSuffix".trimEnd('/')
    val lowerText = text.lowercase()
    val lowerUrl = normalizedUrl.lowercase()
    val kind = when {
        "jellyfin" in lowerText || "jellyfin" in lowerUrl -> ServerKind.JELLYFIN
        "plex" in lowerText || ":32400" in lowerUrl -> ServerKind.PLEX
        "fnos" in lowerText || "飞牛" in text || ":5666" in lowerUrl || ":5667" in lowerUrl -> ServerKind.FNOS
        else -> ServerKind.EMBY
    }
    val username = CLIPBOARD_USER_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        ?: urlUser
    val password = CLIPBOARD_PASS_REGEX.find(text)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
        ?: urlPass
    val hostOnly = if (cleanAuthority.startsWith("[")) {
        cleanAuthority.substringAfter('[').substringBefore(']')
    } else {
        cleanAuthority.substringBefore(':')
    }.trim()
    val displayHint = hostOnly.takeIf { it.isNotEmpty() }?.let { "${kind.displayLabel} · $it" }

    return ParsedClipboardServer(
        serverKind = kind,
        serverUrl = normalizedUrl,
        username = username,
        displayNameHint = displayHint,
        password = password,
    )
}

/**
 * Resolve MIME type for a locally imported subtitle file by extension.
 */
fun subtitleMimeTypeForFilename(filename: String): Pair<String, String>? {
    val lower = filename.trim().lowercase()
    return when {
        lower.endsWith(".ass") -> "ASS" to "text/x-ssa"
        lower.endsWith(".ssa") -> "SSA" to "text/x-ssa"
        lower.endsWith(".srt") -> "SRT" to "application/x-subrip"
        lower.endsWith(".vtt") -> "VTT" to "text/vtt"
        else -> null
    }
}

private val SEASON_EPISODE_REGEX = Regex("S(\\d+)E(\\d+)", RegexOption.IGNORE_CASE)

/**
 * Deterministic numeric ordering for offline episode records so multi-episode series with >= 10
 * episodes NEVER sort lexicographically (`S1E1 -> S1E10 -> S1E2`).
 */
fun sortOfflineEpisodeRecords(records: List<OfflineDownloadRecord>): List<OfflineDownloadRecord> {
    return records.sortedWith(
        compareBy<OfflineDownloadRecord>(
            { rec ->
                rec.seasonNumber ?: rec.subtitle?.let { sub ->
                    SEASON_EPISODE_REGEX.find(sub)?.groupValues?.getOrNull(1)?.toIntOrNull()
                } ?: Int.MAX_VALUE
            },
            { rec ->
                rec.episodeNumber ?: rec.subtitle?.let { sub ->
                    SEASON_EPISODE_REGEX.find(sub)?.groupValues?.getOrNull(2)?.toIntOrNull()
                } ?: Int.MAX_VALUE
            },
            { it.createdAtMs },
            { it.episodeId.orEmpty() },
        ),
    )
}
