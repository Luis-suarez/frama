package io.github.luissuarez.frama.mobile

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.luissuarez.frama.domain.CellularQualityTier
import io.github.luissuarez.frama.domain.OfflineDownloadStatus
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerLoginRequest
import io.github.luissuarez.frama.domain.VideoAspectMode
import io.github.luissuarez.frama.mobile.ui.MobileRoute
import io.github.luissuarez.frama.mobile.ui.MobileSheet
import io.github.luissuarez.frama.mobile.ui.MobileTopTab
import io.github.luissuarez.frama.mobile.ui.ParentalGateAction
import io.github.luissuarez.frama.player.Media3PlayerEngine
import io.github.luissuarez.frama.player.TransportState
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Full real-APK end-to-end instrumentation verification on Frama_Phone_API34 and Frama_Tablet_API34.
 *
 * Connects over real HTTP Emby protocol to the host test media server (`http://127.0.0.1:18096`
 * via `adb reverse`), exercises server onboarding, home/library/search/detail/favorite/played/undo,
 * real disk offline download + real offline playback & resume persistence, real Media3 + FFmpeg +
 * libass playback of an ffmpeg-synthesized bright-scene multi-track MKV on BOTH phone & tablet,
 * real audio/subtitle track switching (ASS -> SRT -> Off -> ASS), seek accuracy, real 1.5x speed
 * clock verification, lock-screen guard, right floating 300dp card + ASS avoidance, Kids Mode
 * cross-space atomic reset + parental arithmetic lock, >=48dp touch targets & TalkBack semantics,
 * real 1.3x large-font scaling without Activity recreation, and full decoder teardown.
 */
@RunWith(AndroidJUnit4::class)
class MobileEndToEndInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MobileMainActivity>()

    private fun serverUrl(): String =
        InstrumentationRegistry.getArguments().getString("frama_test_server_url")
            ?: "http://10.0.2.2:18096"

    private fun runShellCommandFully(cmd: String): String {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val pfd = uiAuto.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            input.readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun captureStage(name: String, settleMs: Long = 1_200L) {
        composeRule.waitForIdle()
        Thread.sleep(settleMs)
        Log.i(CAPTURE_TAG, "STAGE_READY:$name")
        Thread.sleep(1_400L)
    }

    private fun waitUntil(
        timeoutMs: Long = 15_000L,
        diagnostic: () -> String = { "condition not met" },
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(200L)
        }
        assertTrue("Timed out after ${timeoutMs}ms: ${diagnostic()}", predicate())
    }

    private fun hideKeyboard() {
        composeRule.runOnUiThread {
            val imm = composeRule.activity.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(composeRule.activity.window.decorView.windowToken, 0)
            composeRule.activity.currentFocus?.clearFocus()
        }
        composeRule.waitForIdle()
        Thread.sleep(300L)
    }

    private fun assertMinTouchTarget48dp(tag: String) {
        val bounds = composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        assertTrue(
            "Touch target '$tag' width ${bounds.width.value}dp must be >= 48dp",
            bounds.width.value >= 47.5f,
        )
        assertTrue(
            "Touch target '$tag' height ${bounds.height.value}dp must be >= 48dp",
            bounds.height.value >= 47.5f,
        )
    }

    private fun verifyLiveTrackSwitchingSeekAndSpeed(
        engine: Media3PlayerEngine,
        deviceLabel: String,
    ) {
        // Wait for multi-track audio (>=2) and subtitle (>=2, including ASS) discovery
        waitUntil(
            timeoutMs = 10_000L,
            diagnostic = {
                val cat = engine.tracks.value
                "$deviceLabel audio=${cat.audioTracks.map { "${it.label}:${it.isSelected}" }}, " +
                    "sub=${cat.subtitleTracks.map { "${it.label}:ass=${it.isAssSubtitle}:${it.isSelected}" }}"
            },
        ) {
            val cat = engine.tracks.value
            cat.audioTracks.size >= 2 && cat.subtitleTracks.size >= 2
        }

        // 1. Real Audio track switch (AAC -> EAC3 5.1) + assert target selected
        val initialAudio = engine.tracks.value.audioTracks
        val secondAudio = initialAudio[1]
        composeRule.runOnUiThread { engine.selectAudioTrack(secondAudio.id) }
        waitUntil(
            timeoutMs = 6_000L,
            diagnostic = { "$deviceLabel audio tracks after switch: ${engine.tracks.value.audioTracks}" },
        ) {
            engine.tracks.value.audioTracks.any { it.id == secondAudio.id && it.isSelected }
        }

        // 2. Real Subtitle cycle: SRT -> Off -> Restore ASS, asserting every transition
        val subs = engine.tracks.value.subtitleTracks
        val assTrack = subs.firstOrNull { it.isAssSubtitle } ?: subs.first()
        val srtTrack = subs.firstOrNull { it.id != assTrack.id } ?: subs.last()

        composeRule.runOnUiThread { engine.selectSubtitleTrack(srtTrack.id) }
        waitUntil(
            timeoutMs = 6_000L,
            diagnostic = { "$deviceLabel subs after SRT switch: ${engine.tracks.value.subtitleTracks}" },
        ) {
            engine.tracks.value.subtitleTracks.any { it.id == srtTrack.id && it.isSelected }
        }

        composeRule.runOnUiThread { engine.selectSubtitleTrack(null) }
        waitUntil(
            timeoutMs = 6_000L,
            diagnostic = { "$deviceLabel subs after disabling: ${engine.tracks.value.subtitleTracks}" },
        ) {
            engine.tracks.value.subtitleTracks.none { it.isSelected }
        }

        // 2b. Hot-rebuild ExoPlayer (libass OFF -> ON) after manual non-default audio + explicit subtitle OFF:
        // MUST preserve BOTH the manual second audio track AND explicit subtitle OFF (never revert to defaults).
        composeRule.runOnUiThread { engine.setAssLibassEnabled(false) }
        waitUntil(
            timeoutMs = 10_000L,
            diagnostic = {
                "$deviceLabel after libass=false: transport=${engine.state.value.transport}, " +
                    "audio=${engine.tracks.value.audioTracks.map { "${it.label}:${it.isSelected}" }}, " +
                    "subs=${engine.tracks.value.subtitleTracks.map { "${it.label}:${it.isSelected}" }}"
            },
        ) {
            val st = engine.state.value
            val cat = engine.tracks.value
            (st.transport == TransportState.PLAYING || st.transport == TransportState.READY) &&
                cat.audioTracks.any { it.label == secondAudio.label && it.isSelected } &&
                cat.subtitleTracks.none { it.isSelected }
        }
        composeRule.runOnUiThread { engine.setAssLibassEnabled(true) }
        waitUntil(
            timeoutMs = 10_000L,
            diagnostic = {
                "$deviceLabel after libass=true: transport=${engine.state.value.transport}, " +
                    "audio=${engine.tracks.value.audioTracks.map { "${it.label}:${it.isSelected}" }}, " +
                    "subs=${engine.tracks.value.subtitleTracks.map { "${it.label}:${it.isSelected}" }}"
            },
        ) {
            val st = engine.state.value
            val cat = engine.tracks.value
            (st.transport == TransportState.PLAYING || st.transport == TransportState.READY) &&
                cat.audioTracks.any { it.label == secondAudio.label && it.isSelected } &&
                cat.subtitleTracks.none { it.isSelected } &&
                cat.subtitleTracks.any { it.isAssSubtitle }
        }

        val restoredAss = engine.tracks.value.subtitleTracks.firstOrNull { it.isAssSubtitle }
            ?: engine.tracks.value.subtitleTracks.first()
        composeRule.runOnUiThread { engine.selectSubtitleTrack(restoredAss.id) }
        waitUntil(
            timeoutMs = 6_000L,
            diagnostic = { "$deviceLabel subs after restoring ASS: ${engine.tracks.value.subtitleTracks}" },
        ) {
            engine.tracks.value.subtitleTracks.any { it.id == restoredAss.id && it.isSelected }
        }

        // 3. Real accurate Seek to 12,000ms
        composeRule.runOnUiThread { engine.seekTo(12_000L) }
        waitUntil(
            timeoutMs = 5_000L,
            diagnostic = { "$deviceLabel pos after seek(12000): ${engine.currentPositionMs()}" },
        ) {
            engine.currentPositionMs() in 9_500L..16_500L
        }

        // 4. Real 1.5x Sonic speed verification (verify playback clock actually advances faster than 1.0x)
        composeRule.runOnUiThread { engine.setSpeed(1.5f) }
        Thread.sleep(300L)
        assertEquals(1.5f, engine.state.value.playbackSpeed, 0.05f)
        val fastStart = engine.currentPositionMs()
        Thread.sleep(2_000L)
        val fastEnd = engine.currentPositionMs()
        val fastDelta = fastEnd - fastStart
        assertTrue(
            "$deviceLabel 1.5x speed must advance >= 2200ms in 2s wall time (actual=${fastDelta}ms)",
            fastDelta >= 2_200L,
        )

        // Restore 1.0x and seek to 6,000ms then wait 2.7s so a dense 2.5s ASS cue is guaranteed on screen
        composeRule.runOnUiThread {
            engine.setSpeed(1.0f)
            engine.seekTo(6_000L)
        }
        Thread.sleep(2_700L)
    }

    private fun onboardServerIfNeeded(isTablet: Boolean) {
        waitUntil(15_000L) {
            val holder = composeRule.activity.inspectStateHolderForTest()
            holder != null && !holder.uiState.value.isLoadingBootstrap
        }
        val holder = requireNotNull(composeRule.activity.inspectStateHolderForTest())
        if (holder.uiState.value.activeServer == null) {
            waitUntil(10_000L) {
                composeRule.onAllNodesWithTag("input_server_url").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("input_server_name").performTextReplacement("Frama 影院主服")
            composeRule.onNodeWithTag("input_server_url").performTextReplacement(serverUrl())
            composeRule.onNodeWithTag("input_server_user").performTextReplacement("cinema_user")
            composeRule.onNodeWithTag("input_server_pass").performTextReplacement("testpass123")
            runCatching { composeRule.onNodeWithTag("input_server_pass").performImeAction() }
            hideKeyboard()
            composeRule.onNodeWithTag("btn_save_server").performScrollTo()
            if (!isTablet) {
                captureStage("phone_02_add_server", settleMs = 700L)
            }
            composeRule.onNodeWithTag("btn_save_server").performClick()
            composeRule.waitForIdle()
        }

        waitUntil(
            timeoutMs = 20_000L,
            diagnostic = {
                val st = holder.uiState.value
                val directVerify = runCatching {
                    runBlocking {
                        withTimeoutOrNull(4_000L) {
                            holder.verifyServer(serverUrl(), ServerKind.EMBY).toString()
                        } ?: "VERIFY_TIMED_OUT_4S"
                    }
                }.getOrElse { "VERIFY_EXC:${it.javaClass.simpleName}:${it.message}" }
                "url=${serverUrl()}, activeServer=${st.activeServer?.id}, sheet=${st.activeSheet}, " +
                    "homeError=${st.homeError}, toast=${st.toastMessage}, directVerify=$directVerify"
            },
        ) {
            val st = holder.uiState.value
            st.activeServer != null && st.homeData != null && st.homeData.latestSections.isNotEmpty()
        }
    }

    @Test
    fun verifyPhoneFullProductionFlowAndBrightMkvPlayback() {
        // Pre-grant POST_NOTIFICATIONS so Android 14 permission dialog never occludes unattended UI assertions
        runShellCommandFully("pm grant io.github.luissuarez.frama android.permission.POST_NOTIFICATIONS")
        // Confirm baseline fontScale is cleanly 1.0 before any captures
        val baselineScale = composeRule.activity.resources.configuration.fontScale
        assertTrue("Expected baseline fontScale ~1.0, got $baselineScale", baselineScale in 0.95f..1.05f)

        onboardServerIfNeeded(isTablet = false)
        val holder = requireNotNull(composeRule.activity.inspectStateHolderForTest())
        val engine = requireNotNull(composeRule.activity.inspectPlayerEngineForTest())

        // Verify safe 5G cellular default is 1080p · 8 Mbps (NOT unrestricted Original)
        assertEquals(
            "Fresh install 5G quality tier must default to 1080p 8Mbps protection",
            CellularQualityTier.P1080_8M,
            holder.uiState.value.mobileSettings.cellularQuality,
        )

        // 1. Home screen + >=48dp touch target audit on bottom navigation tabs (wait for transient toast to dismiss)
        composeRule.onNodeWithTag("screen_home").assertIsDisplayed()
        waitUntil(6_000L) { holder.uiState.value.toastMessage == null }
        assertMinTouchTarget48dp("nav_tab_home")
        assertMinTouchTarget48dp("nav_tab_library")
        assertMinTouchTarget48dp("nav_tab_search")
        assertMinTouchTarget48dp("nav_tab_settings")
        captureStage("phone_01_home", settleMs = 1_200L)

        // 2. Library tab + filter
        composeRule.onNodeWithTag("nav_tab_library").performClick()
        waitUntil(10_000L) { holder.uiState.value.libraryItems.isNotEmpty() }
        composeRule.onNodeWithTag("screen_library").assertIsDisplayed()
        captureStage("phone_03_library", settleMs = 1_000L)

        // 3. Search tab + live query
        composeRule.onNodeWithTag("nav_tab_search").performClick()
        composeRule.onNodeWithTag("input_search").performTextReplacement("星环")
        hideKeyboard()
        waitUntil(10_000L) { holder.uiState.value.searchResults.isNotEmpty() }
        captureStage("phone_04_search", settleMs = 900L)

        // 4. Open Series detail (雨夜回声) to test seasons, favorite, played/undo, offline cache
        composeRule.runOnUiThread { holder.openDetail("neon-rain") }
        waitUntil(10_000L) {
            val st = holder.uiState.value
            st.detail?.id == "neon-rain" && st.detailEpisodes.isNotEmpty()
        }
        composeRule.onNodeWithTag("screen_detail").assertIsDisplayed()
        assertMinTouchTarget48dp("btn_detail_favorite")
        assertMinTouchTarget48dp("btn_detail_played")
        assertMinTouchTarget48dp("btn_detail_offline")
        captureStage("phone_05_detail", settleMs = 1_000L)

        // Toggle favorite & played + undo via Toast action (assert >=48dp undo hit target & Series episode snapshot restore!)
        composeRule.onNodeWithTag("btn_detail_favorite").performClick()
        Thread.sleep(450L)
        composeRule.onNodeWithTag("btn_detail_favorite").performClick()
        Thread.sleep(450L)
        composeRule.onNodeWithTag("btn_detail_played").performClick()
        waitUntil(5_000L) { holder.uiState.value.toastActionLabel == "撤销" }
        assertMinTouchTarget48dp("btn_toast_action")
        composeRule.onNodeWithTag("btn_toast_action").performClick()
        waitUntil(8_000L) {
            holder.uiState.value.detail?.isPlayed == false &&
                holder.uiState.value.toastMessage?.contains("已撤销") == true
        }
        val restoredS1E1 = holder.uiState.value.detailEpisodes.firstOrNull { it.id == "neon-s1e1" }
        val restoredS1E2 = holder.uiState.value.detailEpisodes.firstOrNull { it.id == "neon-s1e2" }
        assertTrue(
            "Undoing Series mark-watched MUST preserve S1E1 watched status (actual=${restoredS1E1?.playedPercentage})",
            (restoredS1E1?.playedPercentage ?: 0.0) >= 95.0,
        )
        assertTrue(
            "Undoing Series mark-watched MUST preserve S1E2 resume progress (actual=${restoredS1E2?.resumePositionMs})",
            (restoredS1E2?.resumePositionMs ?: 0L) >= 5_000L,
        )

        // Verify Person / Cast filmography page opens and loads real works
        composeRule.runOnUiThread { holder.openPerson("p-chen", "陈砚声") }
        waitUntil(10_000L) {
            holder.uiState.value.route is MobileRoute.Person && holder.uiState.value.personItems.isNotEmpty()
        }
        captureStage("phone_17_person", settleMs = 800L)
        composeRule.runOnUiThread { holder.navigateBack() }
        waitUntil(10_000L) {
            holder.uiState.value.detail?.id == "neon-rain" && holder.uiState.value.detailEpisodes.isNotEmpty()
        }

        // 5. Real disk offline download + real offline playback + resume persistence verification
        composeRule.onNodeWithTag("btn_detail_offline").performClick()
        waitUntil(
            timeoutMs = 25_000L,
            diagnostic = {
                val recs = holder.offlineManager.recordsForProfile(holder.uiState.value.activeProfile.id)
                "offline records=${recs.map { "${it.itemId}/${it.episodeId}:${it.status}:${it.downloadedBytes}/${it.totalBytes}:${it.errorMessage}" }}"
            },
        ) {
            val recs = holder.offlineManager.recordsForProfile(holder.uiState.value.activeProfile.id)
            recs.any { it.status == OfflineDownloadStatus.COMPLETED }
        }
        val completedRec = holder.offlineManager
            .recordsForProfile(holder.uiState.value.activeProfile.id)
            .first { it.status == OfflineDownloadStatus.COMPLETED }
        val diskFile = File(completedRec.localFilePath)
        assertTrue("Offline cached media file must exist on disk", diskFile.isFile)
        assertTrue("Offline cached media file must be > 100KB", diskFile.length() > 100_000L)

        // Verify tapping Play directly from Detail on a cached episode automatically plays locally
        // (zero data!) AND inherits the cloud resume timestamp (~10s) instead of resetting to 00:00!
        composeRule.onNodeWithTag("btn_detail_play").performClick()
        waitUntil(18_000L) {
            val st = engine.state.value
            (st.transport == TransportState.PLAYING || st.transport == TransportState.READY) &&
                !st.videoResolution.isNullOrBlank()
        }
        assertNotNull(
            "Tapping Play on a cached episode from Detail MUST route to local offline playback",
            holder.uiState.value.playingOfflineRecord,
        )
        assertTrue(
            "Offline playback of a cached Series episode MUST preserve episode list & nextEpisode",
            holder.uiState.value.episodeContext.seasonEpisodes.isNotEmpty() &&
                holder.uiState.value.episodeContext.nextEpisode != null,
        )
        Thread.sleep(2_500L)
        assertTrue(
            "Offline playback MUST inherit cloud resume (>=9000ms) instead of resetting to 00:00 (actual=${engine.currentPositionMs()})",
            engine.currentPositionMs() >= 9_000L,
        )
        composeRule.runOnUiThread { holder.exitPlayer() }
        waitUntil(8_000L) {
            engine.state.value.transport == TransportState.IDLE && engine.currentExoPlayer() == null
        }
        val persistedRec = holder.offlineManager
            .recordsForProfile(holder.uiState.value.activeProfile.id)
            .first { it.key == completedRec.key }
        assertTrue(
            "Offline lastPositionMs must preserve/advance beyond cloud resume on exit (actual=${persistedRec.lastPositionMs})",
            persistedRec.lastPositionMs >= 9_000L,
        )

        // Re-open offline playback and confirm it resumes from persisted position
        composeRule.runOnUiThread { holder.playOfflineRecord(persistedRec) }
        waitUntil(18_000L) {
            val st = engine.state.value
            (st.transport == TransportState.PLAYING || st.transport == TransportState.READY) &&
                engine.currentPositionMs() >= 8_500L
        }
        composeRule.runOnUiThread { holder.exitPlayer() }
        waitUntil(8_000L) {
            engine.state.value.transport == TransportState.IDLE && engine.currentExoPlayer() == null
        }

        // 6. Launch real ONLINE playback of Series S1E2 in Phone Portrait mode (explicitly bypass offline cache
        //    so online HTTP range stream, multi-track switching & subtitle memory are thoroughly exercised).
        composeRule.runOnUiThread {
            holder.playItem("neon-s1e2", startFromBeginning = true, preferOfflineCache = false)
        }
        waitUntil(
            timeoutMs = 20_000L,
            diagnostic = {
                val st = engine.state.value
                val tr = engine.tracks.value
                val ui = holder.uiState.value
                "transport=${st.transport}, videoRes=${st.videoResolution}, vDec=${st.activeVideoDecoder}, " +
                    "aDec=${st.activeAudioDecoder}, err=${st.errorMessage}, uiErr=${ui.playerError}, " +
                    "pos=${engine.currentPositionMs()}, audio=${tr.audioTracks.size}, sub=${tr.subtitleTracks.size}"
            },
        ) {
            val st = engine.state.value
            (st.transport == TransportState.PLAYING || st.transport == TransportState.READY) &&
                !st.videoResolution.isNullOrBlank()
        }
        val resText = engine.state.value.videoResolution
        assertNotNull("Decoded videoSize must be > 0", resText)
        assertTrue("Expected 1280x720 video resolution, got $resText", resText!!.startsWith("1280"))
        assertNotNull("Active video decoder name must be populated", engine.state.value.activeVideoDecoder)
        assertNotNull("Active audio decoder name must be populated", engine.state.value.activeAudioDecoder)

        // Assert real playback frame clock progression + allow dense 2.5s ASS cue to appear cleanly
        val posBefore = engine.currentPositionMs()
        Thread.sleep(2_700L)
        val posAfter = engine.currentPositionMs()
        assertTrue("Playback position must advance (before=$posBefore, after=$posAfter)", posAfter > posBefore + 1_200L)
        captureStage("phone_06_player_portrait", settleMs = 600L)

        // 7. Switch to Landscape full-screen cinema & run full track/subtitle/seek/speed/a11y verification
        composeRule.runOnUiThread {
            composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        Thread.sleep(1_400L)

        verifyLiveTrackSwitchingSeekAndSpeed(engine, deviceLabel = "Phone")

        // Real touch double-tap right side (+10s) MUST advance position and NEVER reset to 00:00
        composeRule.runOnUiThread { holder.closeSheet() }
        Thread.sleep(200L)
        val posBeforeDoubleTap = engine.currentPositionMs()
        assertTrue("Expected pos >= 4000ms before double-tap seek, got $posBeforeDoubleTap", posBeforeDoubleTap >= 4_000L)
        composeRule.onNodeWithTag("player_video_stage").performTouchInput {
            doubleClick(Offset(width * 0.82f, height * 0.50f))
        }
        waitUntil(
            timeoutMs = 5_000L,
            diagnostic = {
                "Double-tap +10s failed: before=$posBeforeDoubleTap, after=${engine.currentPositionMs()}"
            },
        ) {
            engine.currentPositionMs() >= posBeforeDoubleTap + 6_500L
        }

        // Seek back to 6s and advance Compose test clock so double-tap +10s ripple dismisses cleanly
        composeRule.runOnUiThread { engine.seekTo(6_000L) }
        composeRule.mainClock.advanceTimeBy(800L)
        composeRule.waitForIdle()
        assertTrue(
            "Double-tap +10s ripple MUST auto-dismiss after 650ms",
            composeRule.onAllNodesWithTag("player_double_tap_ripple").fetchSemanticsNodes().isEmpty(),
        )
        Thread.sleep(2_700L)

        // Ensure bright-scene translucent HUD is visible & verify TalkBack ProgressBarRangeInfo on CinemaSeekBar
        if (composeRule.onAllNodesWithTag("player_landscape_controls").fetchSemanticsNodes().isEmpty()) {
            composeRule.onNodeWithTag("player_video_stage").performClick()
            Thread.sleep(350L)
        }
        val seekNode = composeRule.onNodeWithTag("slider_player_seek").fetchSemanticsNode()
        assertTrue(
            "CinemaSeekBar must expose TalkBack ProgressBarRangeInfo",
            seekNode.config.contains(SemanticsProperties.ProgressBarRangeInfo),
        )
        assertMinTouchTarget48dp("btn_player_play_pause")
        assertMinTouchTarget48dp("btn_player_episodes")
        assertMinTouchTarget48dp("btn_player_tracks")
        assertMinTouchTarget48dp("btn_player_aspect")
        assertMinTouchTarget48dp("btn_player_exit_fullscreen")
        // Verify pinned Exit Fullscreen stays strictly inside visible landscape viewport bounds
        val exitBounds = composeRule.onNodeWithTag("btn_player_exit_fullscreen").getUnclippedBoundsInRoot()
        val landRootW = composeRule.activity.window.decorView.width / composeRule.density.density
        assertTrue(
            "Pinned exit fullscreen button must stay fully visible within viewport (right=${exitBounds.right.value}, rootW=$landRootW)",
            exitBounds.right.value <= landRootW + 1f,
        )
        // Verify first-level aspect button cycles mode (including FILL/ZOOM with libass intact)
        composeRule.onNodeWithTag("btn_player_aspect").performClick()
        waitUntil(3_000L) { holder.uiState.value.aspectMode != VideoAspectMode.FIT }
        composeRule.runOnUiThread { holder.setAspectMode(VideoAspectMode.FILL) }
        Thread.sleep(500L)
        assertTrue("libass must remain enabled under FILL/ZOOM", engine.state.value.assLibassEnabled)
        assertNotNull("Video resolution must remain active under FILL/ZOOM", engine.state.value.videoResolution)
        composeRule.runOnUiThread {
            holder.setAspectMode(VideoAspectMode.FIT)
            holder.dismissToast()
        }
        Thread.sleep(300L)
        captureStage("phone_07_player_landscape_bright", settleMs = 500L)

        // Ensure controls are hidden, then perform a real vertical brightness drag on left half
        // and advance BOTH real clock & Compose test clock past doubleTapTimeoutMillis (300ms) to
        // prove releasing the drag NEVER falls through to onTap (Seat A P1-1 regression guard),
        // followed by a legitimate tap proving normal HUD toggle remains intact.
        if (composeRule.onAllNodesWithTag("player_landscape_controls").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithTag("player_video_stage").performClick()
            composeRule.mainClock.advanceTimeBy(450L)
            composeRule.waitForIdle()
            waitUntil(3_000L) {
                composeRule.onAllNodesWithTag("player_landscape_controls").fetchSemanticsNodes().isEmpty()
            }
        }
        composeRule.onNodeWithTag("player_video_stage").performTouchInput {
            swipe(
                start = Offset(width * 0.25f, height * 0.65f),
                end = Offset(width * 0.25f, height * 0.30f),
                durationMillis = 220L,
            )
        }
        Thread.sleep(400L)
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()
        assertTrue(
            "Releasing a vertical brightness drag MUST NOT fall through to onTap and open HUD",
            composeRule.onAllNodesWithTag("player_landscape_controls").fetchSemanticsNodes().isEmpty(),
        )
        // Confirm normal single tap still toggles HUD cleanly after the post-drag guard window
        composeRule.onNodeWithTag("player_video_stage").performClick()
        composeRule.mainClock.advanceTimeBy(450L)
        composeRule.waitForIdle()
        waitUntil(3_000L) {
            composeRule.onAllNodesWithTag("player_landscape_controls").fetchSemanticsNodes().isNotEmpty()
        }

        // Open right 300dp translucent floating Episodes card (verifies ASS horizontal avoidance scaling)
        composeRule.runOnUiThread { holder.openSheet(MobileSheet.PLAYER_EPISODES) }
        waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("player_right_floating_card").fetchSemanticsNodes().isNotEmpty()
        }
        captureStage("phone_08_player_landscape_episodes_card", settleMs = 900L)

        // Open right 300dp Tracks/Subtitles card
        composeRule.runOnUiThread { holder.openSheet(MobileSheet.PLAYER_TRACKS) }
        Thread.sleep(700L)
        captureStage("phone_09_player_landscape_tracks_card", settleMs = 700L)

        // Verify Audio-Only listening centered "恢复画面" CTA sits ABOVE the full-screen gesture
        // layer and responds to real Compose click (never swallowed by tap/drag detectors), AND
        // is strictly hidden while `screenLocked == true` so lock mode cannot be bypassed.
        composeRule.runOnUiThread {
            holder.closeSheet()
            holder.toggleAudioOnlyMode()
        }
        waitUntil(5_000L) {
            holder.uiState.value.audioOnlyMode &&
                composeRule.onAllNodesWithTag("btn_audio_only_restore_video").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.runOnUiThread { holder.toggleScreenLock() }
        waitUntil(4_000L) {
            holder.uiState.value.screenLocked &&
                composeRule.onAllNodesWithTag("btn_audio_only_restore_video").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(
            "Audio-only restore CTA MUST be hidden while screen is locked",
            composeRule.onAllNodesWithTag("btn_audio_only_restore_video").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.runOnUiThread { holder.toggleScreenLock() }
        waitUntil(4_000L) {
            !holder.uiState.value.screenLocked &&
                composeRule.onAllNodesWithTag("btn_audio_only_restore_video").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_audio_only_restore_video").performClick()
        waitUntil(5_000L) { !holder.uiState.value.audioOnlyMode }
        composeRule.runOnUiThread { holder.dismissToast() }

        // Verify Screen Lock guard suppresses accidental HUD opening, then unlock cleanly
        composeRule.runOnUiThread {
            holder.closeSheet()
            holder.toggleScreenLock()
        }
        waitUntil(4_000L) { holder.uiState.value.screenLocked }
        composeRule.onNodeWithTag("player_video_stage").performClick()
        Thread.sleep(300L)
        assertTrue(
            "Landscape controls must remain suppressed while screen is locked",
            composeRule.onAllNodesWithTag("player_landscape_controls").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.runOnUiThread { holder.toggleScreenLock() }
        waitUntil(4_000L) { !holder.uiState.value.screenLocked }

        // Save manual SRT track selection memory, exit player, verify full release, then reopen
        // and verify Rust SQLite restored subtitleMode == "track" instead of ignored "on".
        val memSubTracks = engine.tracks.value.subtitleTracks
        val memAssTrack = memSubTracks.firstOrNull { it.isAssSubtitle } ?: memSubTracks.first()
        val memSrtTrack = memSubTracks.firstOrNull { it.id != memAssTrack.id } ?: memSubTracks.last()
        composeRule.runOnUiThread {
            engine.selectSubtitleTrack(memSrtTrack.id)
            holder.saveTrackMemory(subtitleTrackId = memSrtTrack.id)
        }
        Thread.sleep(600L)

        // Verify Audio-Only background listening stays alive even while paused (A-P1-5 regression guard)
        composeRule.runOnUiThread {
            holder.toggleAudioOnlyMode()
            engine.pause()
        }
        waitUntil(4_000L) { holder.uiState.value.audioOnlyMode && !engine.state.value.playWhenReady }
        assertTrue(
            "Paused audio-only listening session MUST remain alive across Activity reclamation",
            holder.shouldKeepAudioPlaybackAliveInBackground(),
        )
        composeRule.runOnUiThread {
            holder.toggleAudioOnlyMode()
            engine.play()
        }
        Thread.sleep(300L)

        // Exit player and verify decoder + ExoPlayer instance completely released (zero leaks)
        composeRule.runOnUiThread {
            holder.exitPlayer()
            composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        waitUntil(8_000L) {
            engine.state.value.transport == TransportState.IDLE && engine.currentExoPlayer() == null
        }
        assertEquals(TransportState.IDLE, engine.state.value.transport)
        assertNull("ExoPlayer must be torn down after exitPlayer()", engine.currentExoPlayer())

        // Reopen episode to prove rememberedSelection.subtitleMode == "track" persisted cleanly
        composeRule.runOnUiThread {
            holder.playItem("neon-s1e2", startFromBeginning = true, preferOfflineCache = false)
        }
        waitUntil(18_000L) {
            val st = engine.state.value
            (st.transport == TransportState.PLAYING || st.transport == TransportState.READY) &&
                engine.tracks.value.subtitleTracks.size >= 2
        }
        assertEquals(
            "Manual subtitle selection must persist with mode 'track'",
            "track",
            holder.uiState.value.activePlan?.rememberedSelection?.subtitleMode,
        )
        composeRule.runOnUiThread {
            holder.exitPlayer()
            composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        waitUntil(8_000L) {
            engine.state.value.transport == TransportState.IDLE && engine.currentExoPlayer() == null
        }

        // 8. Settings + Push-to-TV + Offline manager
        composeRule.runOnUiThread { holder.selectTab(MobileTopTab.SETTINGS) }
        waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("screen_settings").fetchSemanticsNodes().isNotEmpty()
        }
        captureStage("phone_10_settings", settleMs = 800L)

        composeRule.runOnUiThread { holder.openSheet(MobileSheet.OFFLINE_MANAGER) }
        Thread.sleep(600L)
        captureStage("phone_11_offline_manager", settleMs = 700L)

        composeRule.runOnUiThread { holder.openSheet(MobileSheet.PUSH_TO_TV) }
        Thread.sleep(600L)
        composeRule.onNodeWithTag("input_tv_push_password").assertIsDisplayed()
        captureStage("phone_12_push_tv", settleMs = 700L)

        // 9. Kids Mode atomic isolation + Parental arithmetic lock verification
        composeRule.runOnUiThread {
            holder.closeSheet()
            holder.switchKidsMode(true)
        }
        waitUntil(10_000L) {
            val st = holder.uiState.value
            st.kidsModeActive && st.route == MobileRoute.Tab(MobileTopTab.HOME)
        }
        assertEquals("Kids Mode must clear previous search query", "", holder.uiState.value.searchQuery)
        val kidsOffline = holder.offlineManager.recordsForProfile(holder.uiState.value.activeProfile.id)
        assertEquals("Kids Mode MUST isolate offline downloads from Personal Space", 0, kidsOffline.size)
        // Wait for transient Kids Mode switch toast to clear so top banner & bottom layout are crisp
        composeRule.runOnUiThread {
            holder.closeSheet()
            holder.dismissToast()
        }
        captureStage("phone_13_kids_mode", settleMs = 800L)

        // Verify opening ADD_SERVER inside Kids Mode is strictly intercepted by Parental Gate,
        // AND passing the Parental Gate genuinely allows adding a dedicated Kids server (zero deadlock!).
        composeRule.runOnUiThread { holder.openSheet(MobileSheet.ADD_SERVER) }
        waitUntil(5_000L) { holder.uiState.value.parentalGate != null }
        val addGate = requireNotNull(holder.uiState.value.parentalGate)
        assertEquals(ParentalGateAction.OPEN_ADD_SERVER, addGate.action)
        assertNull("ADD_SERVER sheet must NOT open before passing Parental Gate", holder.uiState.value.activeSheet)
        composeRule.runOnUiThread { holder.submitParentalGateAnswer(addGate.expectedAnswer.toString()) }
        waitUntil(5_000L) { holder.uiState.value.activeSheet == MobileSheet.ADD_SERVER }

        // Actually add and log into an isolated Kids server to verify zero kids_readonly_borrow deadlock!
        val kidsAddResult = runBlocking {
            holder.addAndLoginServer(
                ServerLoginRequest(
                    serverKind = ServerKind.EMBY,
                    serverUrl = serverUrl(),
                    username = "cinema_user",
                    password = "testpass123",
                    displayName = "儿童专属影院",
                    proxyUrl = null,
                ),
            )
        }
        assertTrue(
            "Adding dedicated server inside Kids Space after Parental Gate MUST succeed: $kidsAddResult",
            kidsAddResult.isSuccess,
        )
        waitUntil(12_000L) {
            holder.uiState.value.kidsModeActive &&
                holder.uiState.value.activeServer != null &&
                holder.uiState.value.homeData != null
        }
        // Offline cache isolation must still hold strictly (0 kids downloads vs 1 personal download)
        assertEquals(
            "Kids Space offline cache must remain strictly isolated from Personal Space",
            0,
            holder.offlineManager.recordsForProfile(holder.uiState.value.activeProfile.id).size,
        )

        // Attempt exiting Kids Mode via Parental Gate: wrong answer rejected, right answer exits
        composeRule.runOnUiThread { holder.requestProtectedAction(ParentalGateAction.EXIT_KIDS_MODE) }
        waitUntil(5_000L) { holder.uiState.value.parentalGate != null }
        val gate = requireNotNull(holder.uiState.value.parentalGate)
        composeRule.runOnUiThread { holder.submitParentalGateAnswer((gate.expectedAnswer + 1).toString()) }
        waitUntil(5_000L) { holder.uiState.value.parentalGate?.errorMessage != null }
        assertTrue("Wrong parental answer must keep Kids Mode active", holder.uiState.value.kidsModeActive)

        composeRule.runOnUiThread { holder.submitParentalGateAnswer(gate.expectedAnswer.toString()) }
        waitUntil(10_000L) { !holder.uiState.value.kidsModeActive && holder.uiState.value.homeData != null }
        assertFalse(holder.uiState.value.kidsModeActive)

        // 10. Real 1.3x Accessibility Large Font scaling verification (asserts fontScale >= 1.29 & ZERO Activity recreation!)
        val activityIdBefore = System.identityHashCode(composeRule.activity)
        try {
            runShellCommandFully("settings put system font_scale 1.3")
            waitUntil(
                timeoutMs = 8_000L,
                diagnostic = { "fontScale=${composeRule.activity.resources.configuration.fontScale}" },
            ) {
                composeRule.activity.resources.configuration.fontScale >= 1.29f
            }
            assertEquals(
                "Changing fontScale must NOT destroy/recreate MobileMainActivity",
                activityIdBefore,
                System.identityHashCode(composeRule.activity),
            )
            // Verify bottom navigation bar retains safe bottom gesture inset after hot 1.3x font scale (B-P1-2)
            composeRule.runOnUiThread { holder.dismissToast() }
            composeRule.waitForIdle()
            val navHomeBounds = composeRule.onNodeWithTag("nav_tab_home").getUnclippedBoundsInRoot()
            val rootHeightDp = composeRule.activity.window.decorView.height / composeRule.density.density
            assertTrue(
                "Bottom nav tab must stay >= 18dp clear above screen bottom edge at 1.3x font (bottom=${navHomeBounds.bottom.value}, rootH=$rootHeightDp)",
                rootHeightDp - navHomeBounds.bottom.value >= 18f,
            )
            captureStage("phone_14_font_130_home", settleMs = 900L)

            composeRule.runOnUiThread { holder.selectTab(MobileTopTab.SETTINGS) }
            waitUntil(6_000L) {
                composeRule.onAllNodesWithTag("screen_settings").fetchSemanticsNodes().isNotEmpty()
            }
            captureStage("phone_15_font_130_settings", settleMs = 800L)

            composeRule.runOnUiThread { holder.openDetail("neon-rain") }
            waitUntil(8_000L) { holder.uiState.value.detail?.id == "neon-rain" }
            captureStage("phone_16_font_130_detail", settleMs = 800L)

            // Verify 1.3x large-font landscape player dock keeps Exit Fullscreen strictly inside viewport
            composeRule.runOnUiThread {
                holder.playItem("neon-s1e2", startFromBeginning = true, preferOfflineCache = false)
                composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            waitUntil(18_000L) {
                val st = engine.state.value
                (st.transport == TransportState.PLAYING || st.transport == TransportState.READY) &&
                    composeRule.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                    !st.videoResolution.isNullOrBlank()
            }
            if (composeRule.onAllNodesWithTag("player_landscape_controls").fetchSemanticsNodes().isEmpty()) {
                composeRule.onNodeWithTag("player_video_stage").performClick()
                Thread.sleep(350L)
            }
            val exit130Bounds = composeRule.onNodeWithTag("btn_player_exit_fullscreen").getUnclippedBoundsInRoot()
            val land130W = composeRule.activity.window.decorView.width / composeRule.density.density
            assertTrue(
                "1.3x large-font landscape Exit Fullscreen MUST stay visible inside viewport (right=${exit130Bounds.right.value}, rootW=$land130W)",
                exit130Bounds.right.value <= land130W + 1f,
            )
            captureStage("phone_18_font_130_player_landscape", settleMs = 700L)

            // Verify 1.3x right floating Tracks/Subtitles card renders tabs & stacked actions cleanly without clipping
            composeRule.runOnUiThread { holder.openSheet(MobileSheet.PLAYER_TRACKS, initialTracksTab = 1) }
            waitUntil(4_000L) { holder.uiState.value.activeSheet == MobileSheet.PLAYER_TRACKS }
            captureStage("phone_19_font_130_tracks_card", settleMs = 500L)

            // Verify landscape Offline button opens right floating card (NOT a modal vertical BottomSheet)
            composeRule.runOnUiThread { holder.openSheet(MobileSheet.PLAYER_OFFLINE) }
            waitUntil(4_000L) { holder.uiState.value.activeSheet == MobileSheet.PLAYER_OFFLINE }
            captureStage("phone_20_player_offline_card", settleMs = 500L)

            composeRule.runOnUiThread {
                holder.closeSheet()
                holder.exitPlayer()
                composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            waitUntil(8_000L) {
                engine.state.value.transport == TransportState.IDLE && engine.currentExoPlayer() == null
            }
        } finally {
            runShellCommandFully("settings put system font_scale 1.0")
            waitUntil(6_000L) { composeRule.activity.resources.configuration.fontScale < 1.05f }
        }
    }

    @Test
    fun verifyTabletExpandedLayoutAndPlayback() {
        onboardServerIfNeeded(isTablet = true)
        val holder = requireNotNull(composeRule.activity.inspectStateHolderForTest())
        val engine = requireNotNull(composeRule.activity.inspectPlayerEngineForTest())

        // 1. Tablet NavigationRail + Home (verify dark taskbar / obsidian canvas; let connect toast dismiss cleanly)
        composeRule.onNodeWithTag("tablet_nav_rail").assertIsDisplayed()
        waitUntil(6_000L) { holder.uiState.value.toastMessage == null }
        assertMinTouchTarget48dp("rail_tab_home")
        assertMinTouchTarget48dp("rail_tab_library")
        assertMinTouchTarget48dp("rail_tab_search")
        assertMinTouchTarget48dp("rail_tab_settings")
        captureStage("tablet_01_home", settleMs = 1_400L)

        // 2. Tablet 5-column poster wall Library
        composeRule.onNodeWithTag("rail_tab_library").performClick()
        waitUntil(10_000L) { holder.uiState.value.libraryItems.isNotEmpty() }
        captureStage("tablet_02_library_5col", settleMs = 1_000L)

        // 3. Tablet 2-column Detail
        composeRule.runOnUiThread { holder.openDetail("neon-rain") }
        waitUntil(10_000L) {
            holder.uiState.value.detail?.id == "neon-rain" && holder.uiState.value.detailEpisodes.isNotEmpty()
        }
        captureStage("tablet_03_detail_2col", settleMs = 1_000L)

        // 4. Verify switching into Kids Mode directly from Detail atomically resets route to Home (no broken detail!)
        composeRule.runOnUiThread { holder.switchKidsMode(true) }
        waitUntil(10_000L) {
            val st = holder.uiState.value
            st.kidsModeActive && st.route == MobileRoute.Tab(MobileTopTab.HOME) && st.detail == null
        }
        composeRule.runOnUiThread { holder.requestProtectedAction(ParentalGateAction.EXIT_KIDS_MODE) }
        waitUntil(5_000L) { holder.uiState.value.parentalGate != null }
        val tabletGate = requireNotNull(holder.uiState.value.parentalGate)
        composeRule.runOnUiThread { holder.submitParentalGateAnswer(tabletGate.expectedAnswer.toString()) }
        waitUntil(10_000L) { !holder.uiState.value.kidsModeActive && holder.uiState.value.homeData != null }

        // 5. Tablet Fullscreen Bright MKV Playback + full track/subtitle/seek/speed/floating-card verification
        composeRule.runOnUiThread { holder.playItem("neon-s1e2", startFromBeginning = true) }
        waitUntil(
            timeoutMs = 20_000L,
            diagnostic = {
                val st = engine.state.value
                "tablet transport=${st.transport}, videoRes=${st.videoResolution}, vDec=${st.activeVideoDecoder}, err=${st.errorMessage}"
            },
        ) {
            val st = engine.state.value
            (st.transport == TransportState.PLAYING || st.transport == TransportState.READY) &&
                !st.videoResolution.isNullOrBlank()
        }
        val tabletRes = engine.state.value.videoResolution
        assertNotNull("Tablet video resolution must be > 0", tabletRes)
        assertTrue("Expected tablet 1280x720 video resolution, got $tabletRes", tabletRes!!.startsWith("1280"))
        assertNotNull("Tablet video decoder must be populated", engine.state.value.activeVideoDecoder)
        assertNotNull("Tablet audio decoder must be populated", engine.state.value.activeAudioDecoder)

        verifyLiveTrackSwitchingSeekAndSpeed(engine, deviceLabel = "Tablet")

        if (composeRule.onAllNodesWithTag("player_landscape_controls").fetchSemanticsNodes().isEmpty()) {
            composeRule.onNodeWithTag("player_video_stage").performClick()
            Thread.sleep(350L)
        }
        val tabletSeekNode = composeRule.onNodeWithTag("slider_player_seek").fetchSemanticsNode()
        assertTrue(
            "Tablet CinemaSeekBar must expose TalkBack ProgressBarRangeInfo",
            tabletSeekNode.config.contains(SemanticsProperties.ProgressBarRangeInfo),
        )
        assertMinTouchTarget48dp("btn_player_play_pause")
        assertMinTouchTarget48dp("btn_player_episodes")
        assertMinTouchTarget48dp("btn_player_tracks")
        assertMinTouchTarget48dp("btn_player_aspect")
        captureStage("tablet_04_player_fullscreen", settleMs = 600L)

        composeRule.runOnUiThread { holder.openSheet(MobileSheet.PLAYER_EPISODES) }
        waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("player_right_floating_card").fetchSemanticsNodes().isNotEmpty()
        }
        captureStage("tablet_05_player_floating_card", settleMs = 800L)

        // Tablet Screen Lock guard verification (both tap suppression AND back/edge-swipe interception)
        composeRule.runOnUiThread {
            holder.closeSheet()
            holder.toggleScreenLock()
        }
        waitUntil(4_000L) { holder.uiState.value.screenLocked }
        composeRule.onNodeWithTag("player_video_stage").performClick()
        Thread.sleep(300L)
        assertTrue(
            "Tablet controls must remain suppressed while screen is locked",
            composeRule.onAllNodesWithTag("player_landscape_controls").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.runOnUiThread { holder.navigateBack() }
        Thread.sleep(250L)
        assertTrue(
            "Tablet locked screen MUST intercept system back / edge-swipe instead of calling exitPlayer()",
            holder.uiState.value.route is MobileRoute.Player && holder.uiState.value.screenLocked,
        )
        composeRule.runOnUiThread { holder.toggleScreenLock() }
        waitUntil(4_000L) { !holder.uiState.value.screenLocked }

        // Clean exit & decoder teardown assertion
        composeRule.runOnUiThread { holder.exitPlayer() }
        waitUntil(8_000L) {
            engine.state.value.transport == TransportState.IDLE && engine.currentExoPlayer() == null
        }
        assertEquals(TransportState.IDLE, engine.state.value.transport)
        assertNull("Tablet ExoPlayer must be torn down after exitPlayer()", engine.currentExoPlayer())
    }

    companion object {
        private const val CAPTURE_TAG = "FRAMA_E2E_CAPTURE"
    }
}
