package io.github.luissuarez.frama.platform

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioFormat
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Process
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.formatDeviceModelLabel
import io.github.luissuarez.frama.domain.resolveDeviceMemoryTier

/**
 * One-shot, exception-safe Android TV hardware capability probe.
 * Inspects ABI/RAM tier, display refresh rates, HDR capabilities, hardware video decoders,
 * and audio passthrough encodings for Settings diagnostics and playback telemetry.
 */
object AndroidDeviceCapabilityProbe {

    @OptIn(UnstableApi::class)
    fun probe(context: Context): DeviceCapabilitySnapshot {
        val appContext = context.applicationContext
        val is64Bit = runCatching { Process.is64Bit() }.getOrDefault(true)
        val primaryAbi = resolveProcessPrimaryAbi(is64Bit)
        val totalRamMb = probeTotalRamMb(appContext)
        val memoryTier = resolveDeviceMemoryTier(
            is64BitProcess = is64Bit,
            totalRamMb = totalRamMb,
        )
        val defaultDisplay = probeDefaultDisplay(appContext)
        val refreshRates = probeSameResolutionRefreshRates(defaultDisplay)
        val hdrTypes = probeHdrTypes(defaultDisplay)
        val hwVideoCodecs = probeHardwareVideoCodecs()
        val passthroughCodecs = probeAudioPassthroughCodecs(appContext)

        val deviceModel = formatDeviceModelLabel(
            manufacturer = Build.MANUFACTURER,
            brand = Build.BRAND,
            model = Build.MODEL,
        )
        return DeviceCapabilitySnapshot(
            deviceModel = deviceModel,
            androidSdk = Build.VERSION.SDK_INT,
            primaryAbi = primaryAbi,
            is64BitProcess = is64Bit,
            totalRamMb = totalRamMb,
            memoryTier = memoryTier,
            supportedRefreshRatesHz = refreshRates,
            supportedHdrTypes = hdrTypes,
            hardwareVideoCodecs = hwVideoCodecs,
            audioPassthroughCodecs = passthroughCodecs,
        )
    }

    private fun resolveProcessPrimaryAbi(is64Bit: Boolean): String {
        val preferred = if (is64Bit) {
            Build.SUPPORTED_64_BIT_ABIS.firstOrNull()
        } else {
            Build.SUPPORTED_32_BIT_ABIS.firstOrNull()
        }
        return preferred
            ?: Build.SUPPORTED_ABIS.firstOrNull()
            ?: "unknown"
    }

    private fun probeTotalRamMb(context: Context): Long = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return@runCatching 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        (info.totalMem / (1024L * 1024L)).coerceAtLeast(0L)
    }.getOrDefault(0L)

    private fun probeDefaultDisplay(context: Context): Display? = runCatching {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        dm?.getDisplay(Display.DEFAULT_DISPLAY)
    }.getOrNull()

    private fun probeSameResolutionRefreshRates(display: Display?): List<Float> = runCatching {
        val d = display ?: return@runCatching emptyList()
        val current = d.mode ?: return@runCatching listOf(d.refreshRate).filter { it.isFinite() && it >= 20f }
        val sameRes = d.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .map { it.refreshRate }
            .filter { it.isFinite() && it >= 20f }
        val list = if (sameRes.isNotEmpty()) sameRes else listOf(current.refreshRate).filter { it.isFinite() && it >= 20f }
        list.distinctBy { kotlin.math.round(it * 100f).toInt() }.sorted()
    }.getOrDefault(emptyList())

    @Suppress("DEPRECATION")
    private fun probeHdrTypes(display: Display?): List<String> = runCatching {
        val types = display?.hdrCapabilities?.supportedHdrTypes ?: return@runCatching emptyList()
        val out = LinkedHashSet<String>()
        for (t in types) {
            when (t) {
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> out.add("Dolby Vision")
                Display.HdrCapabilities.HDR_TYPE_HDR10 -> out.add("HDR10")
                Display.HdrCapabilities.HDR_TYPE_HLG -> out.add("HLG")
                // HDR_TYPE_HDR10_PLUS == 4 (added in API 29)
                4 -> out.add("HDR10+")
            }
        }
        out.toList()
    }.getOrDefault(emptyList())

    private fun probeHardwareVideoCodecs(): List<String> = runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val found = LinkedHashSet<String>()
        for (info in list) {
            if (info.isEncoder) continue
            if (isSoftwareDecoder(info)) continue
            for (mime in info.supportedTypes) {
                when (mime.lowercase()) {
                    MimeTypes.VIDEO_H265 -> found.add("HEVC")
                    MimeTypes.VIDEO_H264 -> found.add("H.264")
                    MimeTypes.VIDEO_AV1 -> found.add("AV1")
                    MimeTypes.VIDEO_VP9 -> found.add("VP9")
                    MimeTypes.VIDEO_DOLBY_VISION -> found.add("DV")
                    MimeTypes.VIDEO_MPEG2 -> found.add("MPEG2")
                }
            }
        }
        found.toList()
    }.getOrDefault(emptyList())

    private fun isSoftwareDecoder(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (info.isSoftwareOnly) return true
        }
        val lower = info.name.lowercase()
        return lower.startsWith("c2.android.") ||
            lower.startsWith("omx.google.") ||
            lower.startsWith("omx.ffmpeg.") ||
            lower.contains(".sw.")
    }

    @OptIn(UnstableApi::class)
    private fun probeAudioPassthroughCodecs(context: Context): List<String> = runCatching {
        val caps = AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null)
        val out = LinkedHashSet<String>()
        if (caps.supportsEncoding(AudioFormat.ENCODING_AC3)) out.add("AC3")
        if (caps.supportsEncoding(AudioFormat.ENCODING_E_AC3)) out.add("EAC3")
        if (caps.supportsEncoding(AudioFormat.ENCODING_E_AC3_JOC)) out.add("Atmos")
        if (caps.supportsEncoding(AudioFormat.ENCODING_DTS)) out.add("DTS")
        if (caps.supportsEncoding(AudioFormat.ENCODING_DTS_HD)) out.add("DTS-HD")
        if (caps.supportsEncoding(AudioFormat.ENCODING_DOLBY_TRUEHD)) out.add("TrueHD")
        out.toList()
    }.getOrDefault(emptyList())
}
