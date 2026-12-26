package io.github.luissuarez.frama.domain

enum class DeviceMemoryTier(
    val storageKey: String,
    val label: String,
) {
    LOW_32BIT("low_32bit", "低内存 / 32位"),
    STANDARD("standard", "标准 64位"),
    HIGH("high", "高配 64位"),
    UNKNOWN("unknown", "未知档位"),
    ;

    companion object {
        fun fromStorageKey(raw: String?): DeviceMemoryTier = when (raw?.trim()?.lowercase()) {
            LOW_32BIT.storageKey -> LOW_32BIT
            STANDARD.storageKey -> STANDARD
            HIGH.storageKey -> HIGH
            else -> UNKNOWN
        }
    }
}

const val LOW_RAM_THRESHOLD_MB: Long = 3_584L
const val HIGH_RAM_THRESHOLD_MB: Long = 6_144L

/**
 * Classify Android TV hardware into memory/architecture tiers for buffer/ASS budgets and
 * stratified playback failure diagnostics (e.g., 32-bit 3GB Sony 75X9500H and 32-bit 4GB TCL 85T7K).
 */
fun resolveDeviceMemoryTier(
    is64BitProcess: Boolean,
    totalRamMb: Long,
): DeviceMemoryTier = when {
    !is64BitProcess || totalRamMb <= LOW_RAM_THRESHOLD_MB -> DeviceMemoryTier.LOW_32BIT
    totalRamMb >= HIGH_RAM_THRESHOLD_MB -> DeviceMemoryTier.HIGH
    else -> DeviceMemoryTier.STANDARD
}

/**
 * Build a clean device model display label from Android `Build.MANUFACTURER` / `Build.BRAND` /
 * `Build.MODEL`, stripping `"unknown"` placeholders (seen on TCL MT5879 firmware where
 * `ro.product.manufacturer` is empty) and avoiding redundant vendor prefixes.
 */
fun formatDeviceModelLabel(
    manufacturer: String?,
    brand: String?,
    model: String?,
): String {
    fun clean(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true)) return null
        return trimmed
    }

    val vendor = clean(manufacturer) ?: clean(brand)
    val cleanedModel = clean(model)
    if (vendor == null && cleanedModel == null) return "Android TV"
    if (vendor == null) return cleanedModel!!
    if (cleanedModel == null) return vendor
    if (cleanedModel.equals(vendor, ignoreCase = true)) return cleanedModel
    if (cleanedModel.startsWith(vendor, ignoreCase = true)) {
        val next = cleanedModel.getOrNull(vendor.length)
        if (next == null || next == ' ' || next == '_' || next == '-' || next == '/') {
            return cleanedModel
        }
    }
    return "$vendor $cleanedModel"
}

data class DeviceCapabilitySnapshot(
    val deviceModel: String = "Android TV",
    val androidSdk: Int = 0,
    val primaryAbi: String = "unknown",
    val is64BitProcess: Boolean = true,
    val totalRamMb: Long = 0L,
    val memoryTier: DeviceMemoryTier = DeviceMemoryTier.UNKNOWN,
    val supportedRefreshRatesHz: List<Float> = emptyList(),
    val supportedHdrTypes: List<String> = emptyList(),
    val hardwareVideoCodecs: List<String> = emptyList(),
    val audioPassthroughCodecs: List<String> = emptyList(),
) {
    fun formatRefreshRatesSummary(): String {
        if (supportedRefreshRatesHz.isEmpty()) return "未探测"
        return supportedRefreshRatesHz
            .distinctBy { kotlin.math.round(it * 100f).toInt() }
            .sorted()
            .joinToString(" / ") { hz ->
                val rounded = kotlin.math.round(hz)
                if (kotlin.math.abs(hz - rounded) < 0.01f) {
                    "${rounded.toInt()}Hz"
                } else {
                    val hundredths = kotlin.math.round(hz * 100f).toInt()
                    "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}Hz"
                }
            }
    }

    fun displayMemoryTierLabel(): String = when {
        memoryTier == DeviceMemoryTier.LOW_32BIT && !is64BitProcess && totalRamMb > LOW_RAM_THRESHOLD_MB ->
            "32位内存保护"
        memoryTier == DeviceMemoryTier.LOW_32BIT && is64BitProcess && totalRamMb == 0L ->
            "内存未知 / 保守模式"
        memoryTier == DeviceMemoryTier.LOW_32BIT && is64BitProcess && totalRamMb in 1L..LOW_RAM_THRESHOLD_MB ->
            "低内存"
        else -> memoryTier.label
    }

    fun formatHardwareSummary(): String = buildString {
        append(deviceModel)
        if (androidSdk > 0) append(" · Android API $androidSdk")
        append(" · $primaryAbi")
        if (totalRamMb > 0L) {
            val gbTenths = kotlin.math.round(totalRamMb / 102.4).toInt()
            append(" · ${gbTenths / 10}.${gbTenths % 10}GB")
        }
        append("（${displayMemoryTierLabel()}）")
    }
}

enum class PlaybackFailureCategory(
    val storageKey: String,
    val displayLabel: String,
) {
    DECODER_UNSUPPORTED("decoder_unsupported", "视频解码不支持"),
    AUDIO_SINK("audio_sink", "音频输出失败"),
    SUBTITLE_RENDER("subtitle_render", "字幕渲染失败"),
    CONTAINER_DEMUX("container_demux", "封装格式解析失败"),
    NETWORK_HTTP("network_http", "网络传输中断"),
    LINK_EXPIRED("link_expired", "直链签名过期"),
    UNKNOWN("unknown", "其他播放异常"),
    ;

    companion object {
        fun fromStorageKey(raw: String?): PlaybackFailureCategory = when (raw?.trim()?.lowercase()) {
            DECODER_UNSUPPORTED.storageKey -> DECODER_UNSUPPORTED
            AUDIO_SINK.storageKey -> AUDIO_SINK
            SUBTITLE_RENDER.storageKey -> SUBTITLE_RENDER
            CONTAINER_DEMUX.storageKey -> CONTAINER_DEMUX
            NETWORK_HTTP.storageKey -> NETWORK_HTTP
            LINK_EXPIRED.storageKey -> LINK_EXPIRED
            else -> UNKNOWN
        }
    }
}

data class PlaybackFailureSampleInput(
    val category: PlaybackFailureCategory,
    val errorCode: String,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val container: String? = null,
    val hdrFormat: String? = null,
    val deviceAbi: String,
    val memoryTier: String,
    val androidSdk: Int,
    val usedLocalRelay: Boolean,
    val assLibassEnabled: Boolean,
    val autoFrameRateEnabled: Boolean,
)

data class PlaybackFailureBucket(
    val category: PlaybackFailureCategory,
    val count: Int,
)

data class PlaybackFailureSummaryItem(
    val id: Long,
    val category: PlaybackFailureCategory,
    val errorCode: String,
    val videoCodec: String?,
    val audioCodec: String?,
    val container: String?,
    val hdrFormat: String?,
    val deviceAbi: String,
    val memoryTier: String,
    val androidSdk: Int,
    val usedLocalRelay: Boolean,
    val assLibassEnabled: Boolean,
    val autoFrameRateEnabled: Boolean,
    val recordedAt: Long,
)

data class PlaybackDiagnosticsSummary(
    val totalSamples: Int = 0,
    val libmpvThreshold: Int = 100,
    val thresholdReached: Boolean = false,
    val buckets: List<PlaybackFailureBucket> = emptyList(),
    val recentSamples: List<PlaybackFailureSummaryItem> = emptyList(),
)

/**
 * Sanitized failure report emitted by native PlayerEngine so PlayerScreen can persist it into
 * Rust Core's local diagnostics table without passing URLs, tokens, or media titles.
 */
data class PlaybackFailureReport(
    val reportId: Long,
    val category: PlaybackFailureCategory,
    val errorCode: String,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val container: String? = null,
    val hdrFormat: String? = null,
    val usedLocalRelay: Boolean = false,
    val assLibassEnabled: Boolean = true,
    val autoFrameRateEnabled: Boolean = false,
)
