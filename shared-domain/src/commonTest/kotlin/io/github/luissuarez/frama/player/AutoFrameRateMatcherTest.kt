package io.github.luissuarez.frama.player

import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.DeviceMemoryTier
import io.github.luissuarez.frama.domain.resolveDeviceMemoryTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoFrameRateMatcherTest {

    private val sony4kModes = listOf(
        DisplayRefreshMode(modeId = 1, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 60.0f),
        DisplayRefreshMode(modeId = 2, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 59.94f),
        DisplayRefreshMode(modeId = 3, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 50.0f),
        DisplayRefreshMode(modeId = 4, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 30.0f),
        DisplayRefreshMode(modeId = 5, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 24.0f),
        DisplayRefreshMode(modeId = 6, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 23.976f),
        DisplayRefreshMode(modeId = 7, physicalWidth = 1920, physicalHeight = 1080, refreshRateHz = 23.976f),
        DisplayRefreshMode(modeId = 8, physicalWidth = 1920, physicalHeight = 1080, refreshRateHz = 120.0f),
    )

    @Test
    fun exactCinemaCadenceDistinguishes23976From2400AndKeeps4KResolution() {
        val current60 = sony4kModes[0]

        val d23976 = AutoFrameRateMatcher.pickBestMode(23.976f, current60, sony4kModes)
        assertNotNull(d23976)
        assertEquals(6, d23976.targetMode.modeId)
        assertEquals(3840, d23976.targetMode.physicalWidth)
        assertEquals(FrameRateMatchStrategy.EXACT, d23976.strategy)
        assertTrue(d23976.requiresModeSwitch)

        val d2400 = AutoFrameRateMatcher.pickBestMode(24.0f, current60, sony4kModes)
        assertNotNull(d2400)
        assertEquals(5, d2400.targetMode.modeId)
        assertEquals(FrameRateMatchStrategy.EXACT, d2400.strategy)
    }

    @Test
    fun integerMultipleMatches25fpsTo50HzAnd24fpsTo120HzWithoutResolutionDowngrade() {
        val tcl120Modes = listOf(
            DisplayRefreshMode(modeId = 10, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 60.0f),
            DisplayRefreshMode(modeId = 11, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 50.0f),
            DisplayRefreshMode(modeId = 12, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 120.0f),
            DisplayRefreshMode(modeId = 13, physicalWidth = 1920, physicalHeight = 1080, refreshRateHz = 24.0f),
        )
        val current60 = tcl120Modes[0]

        // 24fps on 4K TV advertising 60/50/120Hz (and 1080p@24) must pick 4K@120Hz, NEVER 1080p@24Hz.
        val d24 = AutoFrameRateMatcher.pickBestMode(24.0f, current60, tcl120Modes)
        assertNotNull(d24)
        assertEquals(12, d24.targetMode.modeId)
        assertEquals(3840, d24.targetMode.physicalWidth)
        assertEquals(FrameRateMatchStrategy.INTEGER_MULTIPLE, d24.strategy)

        // 25fps cleanly doubles to 50Hz.
        val d25 = AutoFrameRateMatcher.pickBestMode(25.0f, current60, tcl120Modes)
        assertNotNull(d25)
        assertEquals(11, d25.targetMode.modeId)
        assertEquals(FrameRateMatchStrategy.INTEGER_MULTIPLE, d25.strategy)

        // 30fps matches current 60Hz cleanly -> requiresModeSwitch = false (no screen blanking!).
        val d30 = AutoFrameRateMatcher.pickBestMode(30.0f, current60, tcl120Modes)
        assertNotNull(d30)
        assertEquals(10, d30.targetMode.modeId)
        assertFalse(d30.requiresModeSwitch)
    }

    @Test
    fun cinemaFallbackPicks24HzFor23976WhenTvLacksFractionalMode() {
        val noFractionalModes = listOf(
            DisplayRefreshMode(modeId = 1, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 60.0f),
            DisplayRefreshMode(modeId = 2, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 24.0f),
        )
        val d = AutoFrameRateMatcher.pickBestMode(23.976f, noFractionalModes[0], noFractionalModes)
        assertNotNull(d)
        assertEquals(2, d.targetMode.modeId)
        assertEquals(FrameRateMatchStrategy.EXACT, d.strategy)

        // Edge case: 23.80fps still lands on 24Hz via NEAREST_CINEMA_CADENCE instead of 60Hz pulldown.
        val dLoose = AutoFrameRateMatcher.pickBestMode(23.80f, noFractionalModes[0], noFractionalModes)
        assertNotNull(dLoose)
        assertEquals(2, dLoose.targetMode.modeId)
        assertEquals(FrameRateMatchStrategy.NEAREST_CINEMA_CADENCE, dLoose.strategy)
    }

    @Test
    fun invalidOrOutOfRangeFrameRateReturnsNullSafely() {
        val cur = sony4kModes[0]
        assertNull(AutoFrameRateMatcher.pickBestMode(0f, cur, sony4kModes))
        assertNull(AutoFrameRateMatcher.pickBestMode(-1f, cur, sony4kModes))
        assertNull(AutoFrameRateMatcher.pickBestMode(Float.NaN, cur, sony4kModes))
        assertNull(AutoFrameRateMatcher.pickBestMode(Float.POSITIVE_INFINITY, cur, sony4kModes))
        assertNull(AutoFrameRateMatcher.pickBestMode(240f, cur, sony4kModes))
        assertNull(AutoFrameRateMatcher.normalizeSurfaceFrameRateHz(-1f))
        assertEquals(23.976f, AutoFrameRateMatcher.normalizeSurfaceFrameRateHz(23.976f))
    }

    @Test
    fun deviceMemoryTierClassifiesSony32BitAndTcl64BitAccurately() {
        // Sony 75X9500H: 32-bit process, ~3GB RAM -> LOW_32BIT
        assertEquals(DeviceMemoryTier.LOW_32BIT, resolveDeviceMemoryTier(is64BitProcess = false, totalRamMb = 3072L))
        // Even a 32-bit process with 4GB RAM is still address-space bound -> LOW_32BIT
        assertEquals(DeviceMemoryTier.LOW_32BIT, resolveDeviceMemoryTier(is64BitProcess = false, totalRamMb = 4096L))
        // TCL 85T7K: 64-bit process, 4GB RAM -> STANDARD
        assertEquals(DeviceMemoryTier.STANDARD, resolveDeviceMemoryTier(is64BitProcess = true, totalRamMb = 4096L))
        // Flagship 64-bit box with 8GB RAM -> HIGH
        assertEquals(DeviceMemoryTier.HIGH, resolveDeviceMemoryTier(is64BitProcess = true, totalRamMb = 8192L))

        val snap = DeviceCapabilitySnapshot(
            deviceModel = "Sony BRAVIA",
            androidSdk = 29,
            primaryAbi = "armeabi-v7a",
            is64BitProcess = false,
            totalRamMb = 3072L,
            memoryTier = DeviceMemoryTier.LOW_32BIT,
            supportedRefreshRatesHz = listOf(60.0f, 23.976f, 24.0f, 59.94f, 60.0f),
        )
        assertEquals("23.98Hz / 24Hz / 59.94Hz / 60Hz", snap.formatRefreshRatesSummary())
        assertTrue(snap.formatHardwareSummary().contains("API 29"))
        assertTrue(snap.formatHardwareSummary().contains("armeabi-v7a"))
    }
}
