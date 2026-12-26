package io.github.luissuarez.frama.ui

import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.SubtitleStylePreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class V11FeaturesTest {

    @Test
    fun resolveSkipPromptDetectsIntroAndOutroAccurately() {
        val plan = PlaybackPlan(
            itemId = "ep-1",
            title = "三体 · S01E01",
            streamUrl = "https://emby.test/stream",
            playSessionId = "ps-1",
            mediaSourceId = "src-1",
            introStartMs = 30_000L,
            introEndMs = 120_000L,
            outroStartMs = 2_400_000L,
        )

        // Before intro
        assertNull(resolveSkipPrompt(plan, 10_000L, introDismissed = false, outroDismissed = false, hasNextEpisode = true))

        // Inside intro window
        assertEquals(
            SkipPrompt.SkipIntro(120_000L),
            resolveSkipPrompt(plan, 45_000L, introDismissed = false, outroDismissed = false, hasNextEpisode = true),
        )

        // Within last 2.5s of intro -> stop showing skip intro prompt
        assertNull(resolveSkipPrompt(plan, 118_500L, introDismissed = false, outroDismissed = false, hasNextEpisode = true))

        // Dismissed intro stays hidden
        assertNull(resolveSkipPrompt(plan, 45_000L, introDismissed = true, outroDismissed = false, hasNextEpisode = true))

        // Outro window with next episode available -> prompt skip to next
        assertEquals(
            SkipPrompt.SkipOutroToNext,
            resolveSkipPrompt(plan, 2_410_000L, introDismissed = true, outroDismissed = false, hasNextEpisode = true),
        )

        // Outro window without next episode -> no skip prompt
        assertNull(resolveSkipPrompt(plan, 2_410_000L, introDismissed = true, outroDismissed = false, hasNextEpisode = false))
    }

    @Test
    fun focusOwnerRespectsSkipPromptPriority() {
        val menu = PlayerMenuState()
        assertEquals(
            PlayerFocusOwner.SKIP_PROMPT_OVERLAY,
            menu.focusOwner(hasError = false, autoNextVisible = false, skipPromptVisible = true),
        )
        assertEquals(
            PlayerFocusOwner.AUTO_NEXT_OVERLAY,
            menu.focusOwner(hasError = false, autoNextVisible = true, skipPromptVisible = true),
        )
        assertEquals(
            PlayerFocusOwner.MENU_BAR,
            menu.openBar().focusOwner(hasError = false, autoNextVisible = false, skipPromptVisible = true),
        )
        assertEquals(
            PlayerFocusOwner.SIDE_PANEL,
            menu.openPanel().focusOwner(hasError = false, autoNextVisible = false, skipPromptVisible = true),
        )
    }

    @Test
    fun subtitleStylePresetStorageKeyRoundTripsAndFallsBack() {
        SubtitleStylePreset.entries.forEach { style ->
            assertEquals(style, SubtitleStylePreset.fromStorageKey(style.storageKey))
        }
        assertEquals(SubtitleStylePreset.OUTLINE, SubtitleStylePreset.fromStorageKey(null))
        assertEquals(SubtitleStylePreset.OUTLINE, SubtitleStylePreset.fromStorageKey("unknown"))
    }
}
