package io.github.luissuarez.frama.domain

import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.ExternalSubtitle
import io.github.luissuarez.frama.player.NativePlaybackPhase
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.TransferSpeedEstimator
import io.github.luissuarez.frama.player.formatNetworkSpeed
import io.github.luissuarez.frama.player.isHlsStreamUrl
import io.github.luissuarez.frama.player.resolveAdaptiveBackBufferMs
import io.github.luissuarez.frama.player.resolveAdaptiveTargetBufferBytes
import io.github.luissuarez.frama.player.resolveBufferProfileDurations
import io.github.luissuarez.frama.player.resolveImageMemoryCacheBytes
import io.github.luissuarez.frama.player.shouldForcePausedAssOverlayRefresh
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FramaDomainTest {
    @Test
    fun deviceMetadataUsesFramaDefaultClientName() {
        val meta = DeviceMetadata(
            deviceName = "TCL 85T7K",
            deviceId = "dev-123",
            appVersion = "0.1.0",
        )
        assertEquals("Frama", meta.clientName)
        assertEquals("TCL 85T7K", meta.deviceName)
    }

    @Test
    fun sensitiveModelsRedactSecretsInToString() {
        val login = ServerLoginRequest(
            serverUrl = "https://emby.test:443",
            username = "demo-user",
            password = "SENTINEL_PASSWORD_999",
        )
        assertFalse(login.toString().contains("SENTINEL_PASSWORD_999"))

        val auth = ServerAuthContext(
            serverId = "s1:u1",
            originScheme = "https",
            originHost = "emby.test",
            originPort = 443,
            authorizationHeader = "MediaBrowser Client=\"Frama\", Token=\"SENTINEL_TOKEN_888\"",
        )
        assertFalse(auth.toString().contains("SENTINEL_TOKEN_888"))

        val plan = PlaybackPlan(
            itemId = "m1",
            title = "Dune",
            streamUrl = "https://emby.test/Videos/m1/stream?Static=true&api_key=SENTINEL_API_KEY_777",
            playSessionId = "ps1",
            mediaSourceId = "src1",
            externalSubtitles = listOf(
                ExternalSubtitle(
                    id = "sub-2",
                    label = "简体中文",
                    language = "chi",
                    format = "srt",
                    mimeType = "application/x-subrip",
                    url = "https://emby.test/Videos/m1/src1/Subtitles/2/Stream.srt?api_key=SENTINEL_SUB_KEY_666",
                ),
            ),
        )
        assertFalse(plan.toString().contains("SENTINEL_API_KEY_777"))
        assertFalse(plan.toString().contains("Videos/m1"))
        assertTrue(plan.toString().contains("https://emby.test/<redacted>"))
        assertFalse(plan.externalSubtitles.first().toString().contains("SENTINEL_SUB_KEY_666"))
        assertFalse(plan.externalSubtitles.first().toString().contains("Subtitles/2"))
        assertTrue(plan.externalSubtitles.first().toString().contains("https://emby.test/<redacted>"))

        val pairing = PairingSession(
            pairUrl = "http://192.168.1.5:48123/pair/0123456789abcdef0123456789abcdef",
            token = "0123456789abcdef0123456789abcdef",
            port = 48123,
            expiresInSecs = 300,
        )
        assertFalse(pairing.toString().contains("0123456789abcdef0123456789abcdef"))
        assertTrue(pairing.toString().contains("/pair/REDACTED"))

        val hint = ImportedServerHint(
            serverKind = ServerKind.EMBY,
            name = "Home Emby",
            baseUrl = "https://emby.test/?api_key=LEAK_999",
            username = "demo-user",
            endpointUrls = listOf("https://emby.test/"),
        )
        assertFalse(hint.toString().contains("LEAK_999"))
        assertTrue(hint.toString().contains("api_key=REDACTED"))
    }

    @Test
    fun transferSpeedEstimatorAndNetworkSpeedFormattingAndHlsDetection() {
        val estimator = TransferSpeedEstimator(windowMs = 1_500L, idleResetMs = 1_500L)
        // First sample establishes baseline without emitting a spike.
        assertNull(estimator.sample(totalBytes = 0L, nowMs = 1_000L))
        // No bytes transferred yet -> 0 B/s.
        assertEquals(0L, estimator.sample(totalBytes = 0L, nowMs = 1_500L))
        // 512 KiB transferred over 500 ms -> ~1024 KiB/s (1.0 MB/s).
        val speed1 = estimator.sample(totalBytes = 512L * 1_024L, nowMs = 2_000L)
        assertTrue(speed1 != null && speed1 in 400_000L..1_100_000L, "unexpected speed1=$speed1")
        // Steady 2 MiB/s over sliding window.
        val speed2 = estimator.sample(totalBytes = 512L * 1_024L + 2L * 1_024L * 1_024L, nowMs = 3_000L)
        assertTrue(speed2 != null && speed2 >= 1_500_000L, "unexpected speed2=$speed2")
        // Idle past idleResetMs resets throughput cleanly to 0.
        assertEquals(0L, estimator.sample(totalBytes = 512L * 1_024L + 2L * 1_024L * 1_024L, nowMs = 5_000L))
        // Reset clears internal state.
        estimator.reset()
        assertNull(estimator.sample(totalBytes = 100L, nowMs = 6_000L))

        assertNull(formatNetworkSpeed(null))
        assertEquals("0 KB/s", formatNetworkSpeed(0L))
        assertEquals("512 B/s", formatNetworkSpeed(512L))
        assertEquals("840 KB/s", formatNetworkSpeed(840L * 1_024L))
        assertEquals("12.5 MB/s", formatNetworkSpeed((12.5 * 1_024.0 * 1_024.0).toLong()))

        assertTrue(isHlsStreamUrl("https://emby.test/videos/1/master.m3u8?MediaSourceId=s1"))
        assertTrue(isHlsStreamUrl("http://192.168.1.5:5666/v/media/mg1/preset.m3u8"))
        assertFalse(isHlsStreamUrl("https://emby.test/Videos/1/stream?Static=true"))
    }

    @Test
    fun pausedAssOverlayRefreshOnlyTriggersWhenAssEnabledAndReadyPaused() {
        assertTrue(
            shouldForcePausedAssOverlayRefresh(
                assEnabled = true,
                phase = NativePlaybackPhase.READY,
                playWhenReady = false,
            ),
        )
        assertFalse(
            shouldForcePausedAssOverlayRefresh(
                assEnabled = true,
                phase = NativePlaybackPhase.READY,
                playWhenReady = true,
            ),
        )
        assertFalse(
            shouldForcePausedAssOverlayRefresh(
                assEnabled = true,
                phase = NativePlaybackPhase.BUFFERING,
                playWhenReady = false,
            ),
        )
        assertFalse(
            shouldForcePausedAssOverlayRefresh(
                assEnabled = false,
                phase = NativePlaybackPhase.READY,
                playWhenReady = false,
            ),
        )
    }

    @Test
    fun deviceModelLabelStripsUnknownAndDeduplicatesVendorPrefix() {
        // TCL 85T7K real firmware: ro.product.manufacturer is empty -> Build.MANUFACTURER == "unknown"
        assertEquals(
            "tcl_mt5879_cn",
            formatDeviceModelLabel(
                manufacturer = "unknown",
                brand = "TCL",
                model = "tcl_mt5879_cn",
            ),
        )
        // Brand fallback when model lacks vendor prefix
        assertEquals(
            "TCL 85T7K",
            formatDeviceModelLabel(
                manufacturer = "UNKNOWN",
                brand = "TCL",
                model = "85T7K",
            ),
        )
        // Sony 75X9500H real firmware
        assertEquals(
            "Sony BRAVIA 4K UR3",
            formatDeviceModelLabel(
                manufacturer = "Sony",
                brand = "Sony",
                model = "BRAVIA 4K UR3",
            ),
        )
        // Avoid "Sony Sony BRAVIA 4K" duplication
        assertEquals(
            "Sony BRAVIA 4K",
            formatDeviceModelLabel(
                manufacturer = "Sony",
                brand = "Sony",
                model = "Sony BRAVIA 4K",
            ),
        )
        // All blank/unknown falls back cleanly
        assertEquals(
            "Android TV",
            formatDeviceModelLabel(manufacturer = "unknown", brand = " ", model = "UNKNOWN"),
        )
    }

    @Test
    fun hardwareSummaryDistinguishes32Bit4GbProtectionFromLowRam() {
        val tcl = DeviceCapabilitySnapshot(
            deviceModel = formatDeviceModelLabel("unknown", "TCL", "tcl_mt5879_cn"),
            androidSdk = 30,
            primaryAbi = "armeabi-v7a",
            is64BitProcess = false,
            totalRamMb = 3_789L,
            memoryTier = resolveDeviceMemoryTier(is64BitProcess = false, totalRamMb = 3_789L),
        )
        assertEquals(DeviceMemoryTier.LOW_32BIT, tcl.memoryTier)
        assertEquals(
            "tcl_mt5879_cn · Android API 30 · armeabi-v7a · 3.7GB（32位内存保护）",
            tcl.formatHardwareSummary(),
        )

        val sony = DeviceCapabilitySnapshot(
            deviceModel = formatDeviceModelLabel("Sony", "Sony", "BRAVIA 4K UR3"),
            androidSdk = 29,
            primaryAbi = "armeabi-v7a",
            is64BitProcess = false,
            totalRamMb = 2_867L,
            memoryTier = resolveDeviceMemoryTier(is64BitProcess = false, totalRamMb = 2_867L),
        )
        assertEquals(DeviceMemoryTier.LOW_32BIT, sony.memoryTier)
        assertEquals(
            "Sony BRAVIA 4K UR3 · Android API 29 · armeabi-v7a · 2.8GB（低内存 / 32位）",
            sony.formatHardwareSummary(),
        )

        val box64LowRam = DeviceCapabilitySnapshot(
            deviceModel = "Nvidia SHIELD",
            androidSdk = 31,
            primaryAbi = "arm64-v8a",
            is64BitProcess = true,
            totalRamMb = 3_584L,
            memoryTier = resolveDeviceMemoryTier(is64BitProcess = true, totalRamMb = 3_584L),
        )
        assertEquals(DeviceMemoryTier.LOW_32BIT, box64LowRam.memoryTier)
        assertEquals(
            "Nvidia SHIELD · Android API 31 · arm64-v8a · 3.5GB（低内存）",
            box64LowRam.formatHardwareSummary(),
        )

        // 64-bit device where ActivityManager RAM probe fails (0 MB): never mislabel as "32位"
        val box64UnknownRam = DeviceCapabilitySnapshot(
            deviceModel = "Generic 64 Box",
            androidSdk = 33,
            primaryAbi = "arm64-v8a",
            is64BitProcess = true,
            totalRamMb = 0L,
            memoryTier = resolveDeviceMemoryTier(is64BitProcess = true, totalRamMb = 0L),
        )
        assertEquals(DeviceMemoryTier.LOW_32BIT, box64UnknownRam.memoryTier)
        assertEquals(
            "Generic 64 Box · Android API 33 · arm64-v8a（内存未知 / 保守模式）",
            box64UnknownRam.formatHardwareSummary(),
        )

        // Threshold boundaries: 3585 MB -> STANDARD, 6144 MB -> HIGH
        val std64 = DeviceCapabilitySnapshot(
            deviceModel = "Standard 64 TV",
            androidSdk = 33,
            primaryAbi = "arm64-v8a",
            is64BitProcess = true,
            totalRamMb = 3_585L,
            memoryTier = resolveDeviceMemoryTier(is64BitProcess = true, totalRamMb = 3_585L),
        )
        assertEquals(DeviceMemoryTier.STANDARD, std64.memoryTier)
        assertEquals("标准 64位", std64.displayMemoryTierLabel())

        val high64 = DeviceCapabilitySnapshot(
            deviceModel = "Flagship 64 Box",
            androidSdk = 34,
            primaryAbi = "arm64-v8a",
            is64BitProcess = true,
            totalRamMb = 6_144L,
            memoryTier = resolveDeviceMemoryTier(is64BitProcess = true, totalRamMb = 6_144L),
        )
        assertEquals(DeviceMemoryTier.HIGH, high64.memoryTier)
        assertEquals("高配 64位", high64.displayMemoryTierLabel())

        // 32-bit exact boundary: 3584 MB -> "低内存 / 32位", 3585 MB -> "32位内存保护", 0 MB -> "低内存 / 32位"
        assertEquals(
            "低内存 / 32位",
            DeviceCapabilitySnapshot(
                is64BitProcess = false,
                totalRamMb = 3_584L,
                memoryTier = resolveDeviceMemoryTier(false, 3_584L),
            ).displayMemoryTierLabel(),
        )
        assertEquals(
            "32位内存保护",
            DeviceCapabilitySnapshot(
                is64BitProcess = false,
                totalRamMb = 3_585L,
                memoryTier = resolveDeviceMemoryTier(false, 3_585L),
            ).displayMemoryTierLabel(),
        )
        assertEquals(
            "低内存 / 32位",
            DeviceCapabilitySnapshot(
                is64BitProcess = false,
                totalRamMb = 0L,
                memoryTier = resolveDeviceMemoryTier(false, 0L),
            ).displayMemoryTierLabel(),
        )
    }

    @Test
    fun adaptiveBufferBytesAndImageCacheCapRespectDeviceHeapAndRamLimits() {
        val mb = 1024L * 1024L

        // TCL 85T7K: 4GB RAM (~3789 MB) + largeHeap 512 MB -> HIGH_BITRATE safely gets 192 MB
        assertEquals(
            (192L * mb).toInt(),
            resolveAdaptiveTargetBufferBytes(
                preset = BufferPreset.HIGH_BITRATE,
                maxHeapBytes = 512L * mb,
                totalRamMb = 3_789L,
            ),
        )
        assertEquals(
            (64L * mb).toInt(),
            resolveAdaptiveTargetBufferBytes(
                preset = BufferPreset.STANDARD_LOW_RAM,
                maxHeapBytes = 512L * mb,
                totalRamMb = 3_789L,
            ),
        )

        // Sony 75X9500H: 3GB RAM (~2867 MB) -> STANDARD stays 64 MB, HIGH_BITRATE safely capped at 96 MB
        assertEquals(
            (64L * mb).toInt(),
            resolveAdaptiveTargetBufferBytes(
                preset = BufferPreset.STANDARD_LOW_RAM,
                maxHeapBytes = 512L * mb,
                totalRamMb = 2_867L,
            ),
        )
        assertEquals(
            (96L * mb).toInt(),
            resolveAdaptiveTargetBufferBytes(
                preset = BufferPreset.HIGH_BITRATE,
                maxHeapBytes = 512L * mb,
                totalRamMb = 2_867L,
            ),
        )

        // Restricted non-largeHeap 192 MB Java heap -> never exceeds 45% (~86 MB)
        val nonLargeHeapCap = resolveAdaptiveTargetBufferBytes(
            preset = BufferPreset.HIGH_BITRATE,
            maxHeapBytes = 192L * mb,
            totalRamMb = 3_789L,
        )
        assertTrue(nonLargeHeapCap <= (87L * mb).toInt(), "unexpected cap=$nonLargeHeapCap")
        assertTrue(nonLargeHeapCap >= (80L * mb).toInt(), "unexpected cap=$nonLargeHeapCap")

        // Unknown RAM (0 MB) -> conservative 96 MB ceiling
        assertEquals(
            (96L * mb).toInt(),
            resolveAdaptiveTargetBufferBytes(
                preset = BufferPreset.HIGH_BITRATE,
                maxHeapBytes = 512L * mb,
                totalRamMb = 0L,
            ),
        )

        // Coil image memory cache stays hard-capped at 32 MB on 32-bit/low-RAM devices even with 512 MB largeHeap
        assertEquals(32L * mb, resolveImageMemoryCacheBytes(maxHeapBytes = 512L * mb, lowRamMode = true))
        assertEquals(48L * mb, resolveImageMemoryCacheBytes(maxHeapBytes = 512L * mb, lowRamMode = false))
        assertEquals(12L * mb, resolveImageMemoryCacheBytes(maxHeapBytes = 64L * mb, lowRamMode = true))
    }

    @Test
    fun bufferProfileDurationsAndAdaptiveBackBufferSatisfyLoadControlInvariants() {
        val mb = 1024L * 1024L

        BufferPreset.entries.forEach { preset ->
            val d = resolveBufferProfileDurations(preset)
            assertTrue(d.bufferForPlaybackMs in 500..1_500, "startup threshold out of range for $preset: $d")
            assertTrue(d.bufferForPlaybackAfterRebufferMs >= d.bufferForPlaybackMs, "rebuffer < playback for $preset")
            assertTrue(d.minBufferMs >= d.bufferForPlaybackMs, "minBuffer < playback for $preset")
            assertTrue(d.minBufferMs >= d.bufferForPlaybackAfterRebufferMs, "minBuffer < rebuffer for $preset")
            assertTrue(d.maxBufferMs >= d.minBufferMs, "maxBuffer < minBuffer for $preset")
            assertTrue(d.backBufferMs >= 10_000, "backBuffer must cover at least one -10s rewind for $preset")
        }

        // HIGH_BITRATE startup lowered to 1.2s for snappy playback start while preserving 90s forward window.
        val high = resolveBufferProfileDurations(BufferPreset.HIGH_BITRATE)
        assertEquals(1_200, high.bufferForPlaybackMs)
        assertEquals(90_000, high.maxBufferMs)

        // TCL 85T7K (4GB + largeHeap 512MB) gets full 15s back-buffer on HIGH_BITRATE.
        assertEquals(
            15_000,
            resolveAdaptiveBackBufferMs(
                preset = BufferPreset.HIGH_BITRATE,
                maxHeapBytes = 512L * mb,
                totalRamMb = 3_789L,
            ),
        )
        // Sony 75X9500H (3GB RAM) and restricted non-largeHeap runtimes cap back-buffer at 10s.
        assertEquals(
            10_000,
            resolveAdaptiveBackBufferMs(
                preset = BufferPreset.HIGH_BITRATE,
                maxHeapBytes = 512L * mb,
                totalRamMb = 2_867L,
            ),
        )
        assertEquals(
            10_000,
            resolveAdaptiveBackBufferMs(
                preset = BufferPreset.HIGH_BITRATE,
                maxHeapBytes = 192L * mb,
                totalRamMb = 3_789L,
            ),
        )
    }

    @Test
    fun phase1PasswordlessHttpProxyParserNormalizesValidAndRejectsUnsupported() {
        assertEquals(
            "http://192.168.1.10:7890",
            normalizePasswordlessHttpProxyUrl("192.168.1.10:7890"),
        )
        assertEquals(
            "http://192.168.1.10:7890",
            normalizePasswordlessHttpProxyUrl("  HTTP://192.168.1.10:7890/ "),
        )
        assertEquals(
            "http://[::1]:7890",
            normalizePasswordlessHttpProxyUrl("[::1]:7890"),
        )
        listOf(
            null,
            "",
            "   ",
            "https://192.168.1.10:7890",
            "socks5://192.168.1.10:7890",
            "socks5h://192.168.1.10:7890",
            "http://user:pass@192.168.1.10:7890",
            "http://192.168.1.10",
            "http://192.168.1.10:0",
            "http://192.168.1.10:70000",
            "http://192.168.1.10:7890/path",
            "http://192.168.1.10:7890?k=v",
        ).forEach { bad ->
            assertNull(
                normalizePasswordlessHttpProxyUrl(bad),
                "expected invalid proxy `$bad` to be rejected",
            )
        }
    }
}
