package io.github.luissuarez.frama.ui

import io.github.luissuarez.frama.domain.DeviceCapabilitySnapshot
import io.github.luissuarez.frama.domain.DeviceMemoryTier
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.domain.RememberedTrackSelection
import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.SubtitleTrackResolution
import io.github.luissuarez.frama.player.TrackInfo
import io.github.luissuarez.frama.player.TransportState
import io.github.luissuarez.frama.player.resolveInitialAudioTrackId
import io.github.luissuarez.frama.player.resolveInitialSubtitleTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerMenuStateTest {
    @Test
    fun menuBarHighlightsTabsAndOkOpensRightSidePanelWhileBackReturnsToSameTab() {
        val initial = PlayerMenuState()
        assertFalse(initial.drawerVisible)
        assertFalse(initial.menuBarVisible)
        assertFalse(initial.panelOpen)
        assertEquals(PlayerFocusOwner.PLAYER_SURFACE, initial.focusOwner(hasError = false))

        // Pressing UP/DOWN opens bottom menu bar ONLY (no right-side options panel yet).
        val barOpen = initial.openBar()
        assertTrue(barOpen.menuBarVisible)
        assertFalse(barOpen.panelOpen)
        assertEquals(PlayerDrawerTab.AUDIO, barOpen.selectedTab)
        assertEquals(PlayerFocusOwner.MENU_BAR, barOpen.focusOwner(hasError = false))

        // Moving left/right on bottom menu bar highlights Subtitle without opening side panel.
        val focusedSub = barOpen.selectTab(PlayerDrawerTab.SUBTITLE)
        assertEquals(PlayerDrawerTab.SUBTITLE, focusedSub.selectedTab)
        assertFalse(focusedSub.panelOpen)
        assertEquals(PlayerFocusOwner.MENU_BAR, focusedSub.focusOwner(hasError = false))

        // Pressing OK opens the right-side floating panel for Subtitle.
        val sideOpen = focusedSub.openPanel(PlayerDrawerTab.SUBTITLE)
        assertTrue(sideOpen.panelOpen)
        assertTrue(sideOpen.menuBarVisible)
        assertEquals(PlayerFocusOwner.SIDE_PANEL, sideOpen.focusOwner(hasError = false))

        // First Back closes right-side panel and returns focus cleanly to the Subtitle pill on bottom bar.
        val backToBar = sideOpen.closePanel()
        assertFalse(backToBar.panelOpen)
        assertTrue(backToBar.menuBarVisible)
        assertEquals(PlayerDrawerTab.SUBTITLE, backToBar.selectedTab)
        assertEquals(PlayerFocusOwner.MENU_BAR, backToBar.focusOwner(hasError = false))

        // Second Back dismisses bottom bar completely back to playback surface.
        val closed = backToBar.closeAll()
        assertFalse(closed.drawerVisible)
        assertEquals(PlayerFocusOwner.PLAYER_SURFACE, closed.focusOwner(hasError = false))
    }

    @Test
    fun errorDialogTakesFocusUnlessSourceSidePanelIsExplicitlyOpened() {
        val closed = PlayerMenuState()
        assertEquals(PlayerFocusOwner.ERROR_DIALOG, closed.focusOwner(hasError = true))

        val sourcePanel = closed.openPanel(PlayerDrawerTab.SOURCE)
        assertEquals(PlayerFocusOwner.SIDE_PANEL, sourcePanel.focusOwner(hasError = true))
    }

    @Test
    fun floatingRightPanelUsesSpaciousRoundedGeometryAndPreservesSubtitleClearance() {
        assertEquals(280f, PLAYER_FLOATING_PANEL_WIDTH_DP.value)
        assertEquals(26f, PLAYER_FLOATING_PANEL_END_MARGIN_DP.value)
        assertEquals(320f, PLAYER_FLOATING_PANEL_MAX_HEIGHT_DP.value)

        // Centered vertically on 540dp 1080p viewport leaves >= 110dp below + full center horizontal stage.
        val bottomClearanceDp = (540f - PLAYER_FLOATING_PANEL_MAX_HEIGHT_DP.value) / 2f
        assertTrue(bottomClearanceDp >= 110f)
        val leftClearanceDp = 960f - PLAYER_FLOATING_PANEL_WIDTH_DP.value - PLAYER_FLOATING_PANEL_END_MARGIN_DP.value
        assertTrue(leftClearanceDp >= 640f)
    }

    @Test
    fun progressBarAndControlBarAutoHideAfterInactivityDuringPlayback() {
        // Reproduces Bug: opening bottom control bar via Up/Down/Menu previously blocked auto-hide forever.
        val menuBarOpen = PlayerMenuState().openBar(PlayerDrawerTab.AUDIO)
        assertEquals(
            PLAYER_MENU_BAR_AUTO_HIDE_MS,
            resolvePlayerOverlayAutoHideDelayMs(
                osdVisible = true,
                menuState = menuBarOpen,
                autoNextVisible = false,
                isSeekingPreview = false,
                transport = TransportState.PLAYING,
            ),
        )

        // Returning from right-side panel back to bottom control bar also arms auto-hide.
        val backFromPanel = menuBarOpen.openPanel(PlayerDrawerTab.SUBTITLE).closePanel()
        assertEquals(
            PLAYER_MENU_BAR_AUTO_HIDE_MS,
            resolvePlayerOverlayAutoHideDelayMs(
                osdVisible = true,
                menuState = backFromPanel,
                autoNextVisible = false,
                isSeekingPreview = false,
                transport = TransportState.PLAYING,
            ),
        )

        // Pure OSD (e.g. after Play/Seek settle) auto-hides faster.
        assertEquals(
            PLAYER_OSD_AUTO_HIDE_MS,
            resolvePlayerOverlayAutoHideDelayMs(
                osdVisible = true,
                menuState = PlayerMenuState(),
                autoNextVisible = false,
                isSeekingPreview = false,
                transport = TransportState.PLAYING,
            ),
        )

        // Must NOT auto-hide while editing inside right floating card, paused, or actively seeking.
        assertNull(
            resolvePlayerOverlayAutoHideDelayMs(
                osdVisible = true,
                menuState = menuBarOpen.openPanel(PlayerDrawerTab.SUBTITLE),
                autoNextVisible = false,
                isSeekingPreview = false,
                transport = TransportState.PLAYING,
            ),
        )
        assertNull(
            resolvePlayerOverlayAutoHideDelayMs(
                osdVisible = true,
                menuState = menuBarOpen,
                autoNextVisible = false,
                isSeekingPreview = false,
                transport = TransportState.PAUSED,
            ),
        )
        assertNull(
            resolvePlayerOverlayAutoHideDelayMs(
                osdVisible = true,
                menuState = PlayerMenuState(),
                autoNextVisible = false,
                isSeekingPreview = true,
                transport = TransportState.PLAYING,
            ),
        )
    }

    @Test
    fun rememberedAudioAndSubtitleSelectionRestoresExactAndCrossEpisodePreferences() {
        val audioTracks = listOf(
            TrackInfo(id = "0:0", label = "国语 · CHI · EAC3 · 6ch", language = "chi", codec = "eac3", isSelected = true, streamIndex = 0),
            TrackInfo(id = "0:1", label = "粤语 · CHI · AC3 · 6ch", language = "chi", codec = "ac3", isSelected = false, streamIndex = 1),
            TrackInfo(id = "0:2", label = "English · ENG · TRUEHD · 8ch", language = "eng", codec = "truehd", isSelected = false, streamIndex = 2),
        )

        // Same-source exact streamIndex picks Cantonese directly.
        val exactAudio = resolveInitialAudioTrackId(
            audioTracks = audioTracks,
            remembered = RememberedTrackSelection(
                exactSourceMatch = true,
                audioLanguage = "chi",
                audioLabel = "粤语 · CHI · AC3 · 6ch",
                audioCodec = "ac3",
                audioTrackIndex = 1,
            ),
            fallbackLanguage = "chi",
        )
        assertEquals("0:1", exactAudio)

        // Cross-episode (exactSourceMatch=false, different label format) still distinguishes Cantonese from Mandarin.
        val crossEpAudio = resolveInitialAudioTrackId(
            audioTracks = audioTracks,
            remembered = RememberedTrackSelection(
                exactSourceMatch = false,
                audioLanguage = "chi",
                audioLabel = "粤语 · CHI · AC3",
                audioCodec = "ac3",
                audioTrackIndex = null,
            ),
            fallbackLanguage = "chi",
        )
        assertEquals("0:1", crossEpAudio)

        val subtitleTracks = listOf(
            TrackInfo(id = "1:0", label = "简体中文 · CHI · ASS", language = "chi", codec = "ASS", isSelected = true, streamIndex = 0),
            TrackInfo(id = "1:1", label = "繁体中文 · CHI · ASS", language = "chi", codec = "ASS", isSelected = false, streamIndex = 1),
            TrackInfo(id = "1:2", label = "简英双语 · CHI · SRT", language = "chi", codec = "SRT", isSelected = false, streamIndex = 2, formatId = "ext-5"),
        )

        // Explicit subtitle OFF must stay disabled instead of re-enabling default Chinese subtitle.
        assertEquals(
            SubtitleTrackResolution.Disable,
            resolveInitialSubtitleTrack(
                subtitleTracks = subtitleTracks,
                remembered = RememberedTrackSelection(subtitleMode = "off"),
                fallbackLanguage = "chi",
            ),
        )

        // External subtitle exact formatId hit returns exactMatch=true.
        assertEquals(
            SubtitleTrackResolution.Select("1:2", exactMatch = true),
            resolveInitialSubtitleTrack(
                subtitleTracks = subtitleTracks,
                remembered = RememberedTrackSelection(
                    exactSourceMatch = true,
                    subtitleMode = "track",
                    subtitleLanguage = "chi",
                    subtitleLabel = "简英双语 · CHI · SRT",
                    subtitleExternalId = "ext-5",
                ),
                fallbackLanguage = "chi",
            ),
        )

        // Cross-episode traditional Chinese memory selects Traditional instead of Simplified.
        val tradRes = resolveInitialSubtitleTrack(
            subtitleTracks = subtitleTracks,
            remembered = RememberedTrackSelection(
                exactSourceMatch = false,
                subtitleMode = "track",
                subtitleLanguage = "chi",
                subtitleLabel = "繁中特效 · CHI · ASS",
                subtitleCodec = "ASS",
            ),
            fallbackLanguage = "chi",
        )
        assertTrue(tradRes is SubtitleTrackResolution.Select && tradRes.trackId == "1:1")
    }

    @Test
    fun homeSectionViewAllCardAppearsOnlyWhenMatchingLibraryHasEnoughItems() {
        assertTrue(shouldShowSectionViewAllCard(itemCount = 25, hasMatchingLibrary = true))
        assertTrue(shouldShowSectionViewAllCard(itemCount = HOME_VIEW_ALL_MIN_ITEMS, hasMatchingLibrary = true))
        assertFalse(shouldShowSectionViewAllCard(itemCount = HOME_VIEW_ALL_MIN_ITEMS - 1, hasMatchingLibrary = true))
        assertFalse(shouldShowSectionViewAllCard(itemCount = 25, hasMatchingLibrary = false))
    }

    @Test
    fun episodeContextMergePreservesInitialEpisodesAndWallClockFollowsOverlayVisibility() {
        val ep1 = EpisodeItem(
            id = "ep-1",
            title = "第一集",
            seasonNumber = 1,
            episodeNumber = 1,
            overview = null,
            posterUrl = null,
            durationMs = 2_700_000L,
            resumePositionMs = 0L,
            playedPercentage = null,
        )
        val ep2 = EpisodeItem(
            id = "ep-2",
            title = "第二集",
            seasonNumber = 1,
            episodeNumber = 2,
            overview = null,
            posterUrl = null,
            durationMs = 2_760_000L,
            resumePositionMs = 0L,
            playedPercentage = null,
        )

        val initial = buildInitialEpisodeContextForPlay(
            targetItemId = "ep-1",
            seriesId = "tv-1",
            seasonId = "sea-1",
            seasonEpisodes = listOf(ep1, ep2),
        )
        assertEquals(2, initial.seasonEpisodes.size)
        assertEquals("ep-2", initial.nextEpisode?.id)

        // When background Core refresh fails or returns empty episodes, existing episode picker MUST survive.
        val mergedAfterEmpty = mergeEpisodePlaybackContext(
            existing = initial,
            fetched = EpisodePlaybackContext(seriesId = "tv-1", seasonId = "sea-1"),
            activeItemId = "ep-1",
        )
        assertEquals(2, mergedAfterEmpty.seasonEpisodes.size)
        assertEquals("ep-2", mergedAfterEmpty.nextEpisode?.id)

        // Switching to ep-2 updates nextEpisode cleanly even without a server round-trip.
        val mergedAtLastEp = mergeEpisodePlaybackContext(
            existing = initial,
            fetched = null,
            activeItemId = "ep-2",
        )
        assertEquals(2, mergedAtLastEp.seasonEpisodes.size)
        assertNull(mergedAtLastEp.nextEpisode)

        // Wall-clock appears whenever OSD, bottom menu bar, or right-side panel is visible;
        // hidden during clean playback or error dialog.
        val closedMenu = PlayerMenuState()
        val barMenu = closedMenu.openBar(PlayerDrawerTab.EPISODES)
        val panelMenu = barMenu.openPanel(PlayerDrawerTab.EPISODES)

        assertFalse(shouldShowPlayerWallClock(osdVisible = false, menuState = closedMenu, autoNextVisible = false, hasError = false))
        assertTrue(shouldShowPlayerWallClock(osdVisible = true, menuState = closedMenu, autoNextVisible = false, hasError = false))
        assertTrue(shouldShowPlayerWallClock(osdVisible = false, menuState = barMenu, autoNextVisible = false, hasError = false))
        assertTrue(shouldShowPlayerWallClock(osdVisible = false, menuState = panelMenu, autoNextVisible = false, hasError = false))
        assertFalse(shouldShowPlayerWallClock(osdVisible = true, menuState = barMenu, autoNextVisible = false, hasError = true))
        assertFalse(shouldShowPlayerWallClock(osdVisible = false, menuState = panelMenu, autoNextVisible = true, hasError = false))
    }

    @Test
    fun bottomMenuMovesFocusUpToSeekBarAndDownBackToSelectedTab() {
        val bar = PlayerMenuState().openBar(PlayerDrawerTab.SUBTITLE)
        assertEquals(PlayerFocusOwner.MENU_BAR, bar.focusOwner(hasError = false))
        assertFalse(bar.focusOnSeekBar)

        // Pressing UP from bottom menu moves focus cleanly onto the seek bar without losing selectedTab.
        val onSeek = bar.focusSeekBar()
        assertTrue(onSeek.menuBarVisible)
        assertFalse(onSeek.panelOpen)
        assertTrue(onSeek.focusOnSeekBar)
        assertEquals(PlayerDrawerTab.SUBTITLE, onSeek.selectedTab)
        assertEquals(PlayerFocusOwner.SEEK_BAR, onSeek.focusOwner(hasError = false))

        // Seek bar still auto-hides after inactivity when not actively previewing a scrub.
        assertEquals(
            PLAYER_MENU_BAR_AUTO_HIDE_MS,
            resolvePlayerOverlayAutoHideDelayMs(
                osdVisible = true,
                menuState = onSeek,
                autoNextVisible = false,
                isSeekingPreview = false,
                transport = TransportState.PLAYING,
            ),
        )
        assertNull(
            resolvePlayerOverlayAutoHideDelayMs(
                osdVisible = true,
                menuState = onSeek,
                autoNextVisible = false,
                isSeekingPreview = true,
                transport = TransportState.PLAYING,
            ),
        )

        // Pressing DOWN returns focus cleanly to the previously highlighted bottom menu tab.
        val backToMenu = onSeek.focusMenuBar()
        assertFalse(backToMenu.focusOnSeekBar)
        assertEquals(PlayerDrawerTab.SUBTITLE, backToMenu.selectedTab)
        assertEquals(PlayerFocusOwner.MENU_BAR, backToMenu.focusOwner(hasError = false))

        // Opening side panel or closing menu always resets focusOnSeekBar.
        assertFalse(onSeek.openPanel(PlayerDrawerTab.SPEED).focusOnSeekBar)
        assertFalse(onSeek.closeAll().focusOnSeekBar)

        // Direct openSeekBar() enters bottom bar with focus on SEEK_BAR cleanly.
        val directSeek = PlayerMenuState().openSeekBar()
        assertTrue(directSeek.menuBarVisible)
        assertTrue(directSeek.focusOnSeekBar)
        assertEquals(PlayerFocusOwner.SEEK_BAR, directSeek.focusOwner(hasError = false))
    }

    @Test
    fun cinema3BottomTabsTierFrequencyAndComputeFinishTimeAndAdaptiveBufferCopy() {
        val movieTabs = resolvePrimaryPlayerBottomTabs(hasEpisodes = false)
        assertEquals(
            listOf(PlayerDrawerTab.AUDIO, PlayerDrawerTab.SUBTITLE, PlayerDrawerTab.SPEED, PlayerDrawerTab.MORE),
            movieTabs,
        )
        val seriesTabs = resolvePrimaryPlayerBottomTabs(hasEpisodes = true)
        assertEquals(
            listOf(
                PlayerDrawerTab.EPISODES,
                PlayerDrawerTab.AUDIO,
                PlayerDrawerTab.SUBTITLE,
                PlayerDrawerTab.SPEED,
                PlayerDrawerTab.MORE,
            ),
            seriesTabs,
        )
        assertTrue(PlayerDrawerTab.SOURCE.isSecondaryMoreTab())
        assertTrue(PlayerDrawerTab.SKIP.isSecondaryMoreTab())
        assertTrue(PlayerDrawerTab.BUFFER.isSecondaryMoreTab())
        assertFalse(PlayerDrawerTab.AUDIO.isSecondaryMoreTab())

        // Isolated finish time calculation honors playback speed & midnight wrap cleanly.
        assertEquals("预计 22:30 结束", formatEstimatedFinishTimeHHmm("21:00", remainingMs = 90 * 60_000L, playbackSpeed = 1.0f))
        assertEquals("预计 22:00 结束", formatEstimatedFinishTimeHHmm("21:00", remainingMs = 90 * 60_000L, playbackSpeed = 1.5f))
        assertEquals("预计 00:15 结束", formatEstimatedFinishTimeHHmm("23:45", remainingMs = 30 * 60_000L, playbackSpeed = 1.0f))
        assertNull(formatEstimatedFinishTimeHHmm("21:00", remainingMs = 30_000L, playbackSpeed = 1.0f))

        // Dynamic buffer subtitle reflects 3GB Sony 96MB cap vs 4GB+ 192MB headroom.
        val sony3Gb = DeviceCapabilitySnapshot(totalRamMb = 2_880L, is64BitProcess = false, memoryTier = DeviceMemoryTier.LOW_32BIT)
        val tcl4Gb = DeviceCapabilitySnapshot(totalRamMb = 4_096L, is64BitProcess = true, memoryTier = DeviceMemoryTier.STANDARD)
        assertTrue(playerBufferSubtitle(BufferPreset.HIGH_BITRATE, sony3Gb).contains("96 MB"))
        assertTrue(playerBufferSubtitle(BufferPreset.HIGH_BITRATE, tcl4Gb).contains("192 MB"))

        // 1.A quick-play return stack preserves Detail refreshNonce and returns Home untouched.
        val detailReturn = AppScreen.Detail(itemId = "m1", returnTo = AppScreen.Main(TvDestination.HOME), refreshNonce = 2)
        val resolvedDetail = resolvePlayerExitDestination(detailReturn) as AppScreen.Detail
        assertEquals(3, resolvedDetail.refreshNonce)
        assertEquals(AppScreen.Main(TvDestination.HOME), resolvePlayerExitDestination(AppScreen.Main(TvDestination.HOME)))
    }
}
