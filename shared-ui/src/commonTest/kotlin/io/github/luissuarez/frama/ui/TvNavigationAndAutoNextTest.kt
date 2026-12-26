package io.github.luissuarez.frama.ui

import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.player.BufferPreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvNavigationAndAutoNextTest {

    @Test
    fun backActionRoutesContentToRailNonHomeToHomeAndHomeTwiceToExit() {
        // Content focused on any tab -> move focus back to left rail first.
        assertEquals(
            MainBackAction.FOCUS_RAIL,
            resolveMainBackAction(TvDestination.SEARCH, railHasFocus = false, exitPromptArmed = false),
        )
        assertEquals(
            MainBackAction.FOCUS_RAIL,
            resolveMainBackAction(TvDestination.HOME, railHasFocus = false, exitPromptArmed = true),
        )

        // Rail focused on non-Home -> jump to Home rail tab.
        assertEquals(
            MainBackAction.SWITCH_TO_HOME_RAIL,
            resolveMainBackAction(TvDestination.SETTINGS, railHasFocus = true, exitPromptArmed = false),
        )

        // Rail focused on Home -> arm exit toast first, then exit on second press.
        assertEquals(
            MainBackAction.ARM_EXIT_PROMPT,
            resolveMainBackAction(TvDestination.HOME, railHasFocus = true, exitPromptArmed = false),
        )
        assertEquals(
            MainBackAction.EXIT_APP,
            resolveMainBackAction(TvDestination.HOME, railHasFocus = true, exitPromptArmed = true),
        )
    }

    @Test
    fun autoNextStateCountsDownCleanlyAndTakesFocusPriorityOverSurface() {
        val next = EpisodeItem(
            id = "ep-2",
            title = "第二集",
            seasonNumber = 1,
            episodeNumber = 2,
            overview = null,
            posterUrl = null,
            durationMs = 2_400_000L,
            resumePositionMs = 0L,
            playedPercentage = null,
        )

        val started = AutoNextState().start(next, countdownSeconds = 5)
        assertTrue(started.visible)
        assertEquals(5, started.secondsRemaining)
        assertEquals("ep-2", started.nextEpisode?.id)

        val menu = PlayerMenuState()
        assertEquals(
            PlayerFocusOwner.AUTO_NEXT_OVERLAY,
            menu.focusOwner(hasError = false, autoNextVisible = true),
        )
        // Opening bottom menu bar or side panel still prioritizes menu focus cleanly.
        assertEquals(
            PlayerFocusOwner.MENU_BAR,
            menu.openBar().focusOwner(hasError = false, autoNextVisible = true),
        )
        assertEquals(
            PlayerFocusOwner.SIDE_PANEL,
            menu.openPanel().focusOwner(hasError = false, autoNextVisible = true),
        )

        val afterTwoTicks = started.tick().tick()
        assertEquals(3, afterTwoTicks.secondsRemaining)

        val dismissed = afterTwoTicks.dismiss()
        assertFalse(dismissed.visible)
        assertNull(dismissed.nextEpisode)
    }

    @Test
    fun searchHistoryDeduplicatesCaseInsensitivelyAndCapsEntries() {
        var history = emptyList<String>()
        history = recordSearchHistory(history, "Dune", maxEntries = 3)
        history = recordSearchHistory(history, "三体", maxEntries = 3)
        history = recordSearchHistory(history, "星际穿越", maxEntries = 3)
        history = recordSearchHistory(history, "dune", maxEntries = 3)
        assertEquals(listOf("dune", "星际穿越", "三体"), history)

        history = recordSearchHistory(history, "诛仙", maxEntries = 3)
        assertEquals(listOf("诛仙", "dune", "星际穿越"), history)

        // Blank query leaves history untouched.
        assertEquals(history, recordSearchHistory(history, "   ", maxEntries = 3))
    }

    @Test
    fun bufferPresetStorageKeyRoundTripsAndFallsBackSafely() {
        BufferPreset.entries.forEach { preset ->
            assertEquals(preset, BufferPreset.fromStorageKey(preset.storageKey))
        }
        assertEquals(BufferPreset.STANDARD_LOW_RAM, BufferPreset.fromStorageKey(null))
        assertEquals(BufferPreset.STANDARD_LOW_RAM, BufferPreset.fromStorageKey("invalid"))
    }
}
