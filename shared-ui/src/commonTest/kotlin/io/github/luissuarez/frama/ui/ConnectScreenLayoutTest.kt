package io.github.luissuarez.frama.ui

import io.github.luissuarez.frama.domain.UserProfile
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectScreenLayoutTest {

    @Test
    fun standard1080pWithErrorBannerAndSavedServersFitsBothPanesWithoutClipping() {
        // Reproduces 1920x1080 @ 320dpi (960x540dp) with an error banner and saved servers:
        // previously the left Refresh button collapsed to a thin slit and the saved-servers row was clipped to 0dp.
        val layout = resolveConnectScreenLayout(
            viewportWidthDp = 960f,
            viewportHeightDp = 540f,
            hasStatusBanner = true,
            hasExistingServers = true,
            hasPlexPin = false,
        )

        assertTrue(
            layout.outerVerticalPaddingDp >= 27f,
            "TV overscan vertical padding must stay >= 27dp, got ${layout.outerVerticalPaddingDp}",
        )
        assertTrue(
            layout.headerStatusInline,
            "960dp-wide 1080p header should place status/error pill inline to avoid crushing panes vertically",
        )
        assertTrue(
            layout.estimatedLeftContentHeightDp <= layout.estimatedAvailablePaneHeightDp,
            "Left QR pane (${layout.estimatedLeftContentHeightDp}dp) overflows available height (${layout.estimatedAvailablePaneHeightDp}dp)",
        )
        assertTrue(
            layout.estimatedRightContentHeightDp <= layout.estimatedAvailablePaneHeightDp,
            "Right form + saved servers pane (${layout.estimatedRightContentHeightDp}dp) overflows available height (${layout.estimatedAvailablePaneHeightDp}dp)",
        )
        assertTrue(
            layout.qrSizeDp in 136f..168f,
            "QR code must remain large and scannable at 1080p, got ${layout.qrSizeDp}dp",
        )
    }

    @Test
    fun standard1080pColdStartWithoutErrorLeavesGenerousSpacing() {
        val layout = resolveConnectScreenLayout(
            viewportWidthDp = 960f,
            viewportHeightDp = 540f,
            hasStatusBanner = false,
            hasExistingServers = false,
            hasPlexPin = false,
        )

        assertTrue(layout.estimatedLeftContentHeightDp <= layout.estimatedAvailablePaneHeightDp)
        assertTrue(layout.estimatedRightContentHeightDp <= layout.estimatedAvailablePaneHeightDp)
        assertTrue(layout.qrSizeDp >= 156f, "Cold-start QR should stay prominent, got ${layout.qrSizeDp}dp")
        assertTrue(layout.rightSectionGapDp >= 10f, "Cold-start form should preserve airy spacing")
    }

    @Test
    fun plexPinExpandedOn1080pKeepsLeftPaneIntactAndFlagsRightScroll() {
        val layout = resolveConnectScreenLayout(
            viewportWidthDp = 960f,
            viewportHeightDp = 540f,
            hasStatusBanner = true,
            hasExistingServers = true,
            hasPlexPin = true,
        )

        assertTrue(layout.estimatedLeftContentHeightDp <= layout.estimatedAvailablePaneHeightDp)
        assertTrue(layout.qrSizeDp >= 136f)
        assertTrue(
            layout.estimatedRightContentHeightDp > layout.estimatedAvailablePaneHeightDp,
            "Plex PIN + saved servers exceeds single-screen height and relies on verticalScroll container",
        )
    }

    @Test
    fun compactHighDpiOrShortViewportStacksBannerAndClampsQrSafely() {
        // Simulates non-standard 1080p @ 420dpi (~731x411dp) or small debug window.
        val layout = resolveConnectScreenLayout(
            viewportWidthDp = 731f,
            viewportHeightDp = 411f,
            hasStatusBanner = true,
            hasExistingServers = true,
            hasPlexPin = false,
        )

        assertFalse(
            layout.headerStatusInline,
            "Narrow viewports (<820dp) should stack the error banner below header so text stays readable",
        )
        assertTrue(
            layout.qrSizeDp >= 112f,
            "QR code must never collapse below minimum scannable floor (112dp), got ${layout.qrSizeDp}dp",
        )
        assertTrue(layout.panePaddingVerticalDp <= 14f)
    }

    @Test
    fun emptyNewProfileExposesConnectProfileSwitcherAndGuidanceSubtitle() {
        val singleProfile = listOf(UserProfile(id = "default", name = "默认成员", isActive = true))
        assertFalse(shouldShowConnectProfileSwitcher(singleProfile))

        val multiProfiles = listOf(
            UserProfile(id = "default", name = "默认成员", isActive = false),
            UserProfile(id = "kids", name = "儿童空间", isActive = true),
        )
        assertTrue(shouldShowConnectProfileSwitcher(multiProfiles))
        val subtitle = resolveConnectHeaderSubtitle(multiProfiles, hasExistingServers = false)
        assertTrue(subtitle.contains("儿童空间"))
        assertTrue(subtitle.contains("切换成员"))
    }
}
