package io.github.luissuarez.frama.player

import androidx.media3.common.PlaybackException
import io.github.luissuarez.frama.domain.PlaybackFailureCategory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidFrameRateControllerTest {

    private class FakeWindowAdapter(
        var modes: List<DisplayRefreshMode>,
        initialModeId: Int,
    ) : FrameRateWindowAdapter {
        var activeModeId: Int = initialModeId
        var failModeSwitchOnce: Boolean = false
        val preferredModeCalls = mutableListOf<Int>()

        override fun currentDisplayMode(): DisplayRefreshMode? =
            modes.firstOrNull { it.modeId == activeModeId }

        override fun supportedDisplayModes(): List<DisplayRefreshMode> = modes

        override fun setPreferredDisplayModeId(modeId: Int): Boolean {
            preferredModeCalls.add(modeId)
            if (failModeSwitchOnce) {
                failModeSwitchOnce = false
                return false
            }
            if (modes.any { it.modeId == modeId }) {
                activeModeId = modeId
            }
            return true
        }
    }

    private class FakeSurfaceHandle(
        override val identity: Any = Any(),
        override var isValid: Boolean = true,
        var failNextSetCount: Int = 0,
    ) : ManagedSurfaceHandle {
        val calls = mutableListOf<Pair<Float, Boolean>>()

        override fun setFrameRate(frameRateHz: Float, seamlessOnly: Boolean): Boolean {
            calls.add(frameRateHz to seamlessOnly)
            if (!isValid) return false
            if (failNextSetCount > 0) {
                failNextSetCount--
                return false
            }
            return true
        }
    }

    private val tvModes = listOf(
        DisplayRefreshMode(modeId = 1, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 60.0f),
        DisplayRefreshMode(modeId = 2, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 50.0f),
        DisplayRefreshMode(modeId = 3, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 24.0f),
        DisplayRefreshMode(modeId = 4, physicalWidth = 3840, physicalHeight = 2160, refreshRateHz = 23.976f),
    )

    @Test
    fun api29SonyPathSwitchesModePreservesOriginalAcrossEpisodesAndRestores60Hz() {
        val window = FakeWindowAdapter(tvModes, initialModeId = 1)
        val ctrl = AndroidFrameRateSurfaceController(window, apiLevel = 29)

        assertNull(ctrl.onVideoFrameRateDetected(23.976f))
        assertTrue(window.preferredModeCalls.isEmpty())

        assertEquals(23.976f, ctrl.setEnabled(true))
        assertEquals(listOf(4), window.preferredModeCalls)

        // Duplicate callback skips redundant switch.
        ctrl.onVideoFrameRateDetected(23.976f)
        assertEquals(listOf(4), window.preferredModeCalls)

        // Next episode switches to 50Hz while keeping original = 60Hz (mode 1).
        assertEquals(50.0f, ctrl.onVideoFrameRateDetected(25.0f))
        assertEquals(listOf(4, 2), window.preferredModeCalls)

        assertTrue(ctrl.clearSession())
        assertEquals(listOf(4, 2, 1), window.preferredModeCalls)
        assertEquals(1, window.activeModeId)
        assertFalse(ctrl.hasPendingRestore())
    }

    @Test
    fun episodeSwitchToUnknownFrameRateAndAnyPlaybackErrorImmediatelyRestore60Hz() {
        val window = FakeWindowAdapter(tvModes, initialModeId = 1)
        val ctrl = AndroidFrameRateSurfaceController(window, apiLevel = 29)
        ctrl.setEnabled(true)

        // 60Hz -> 24Hz
        assertEquals(24.0f, ctrl.onVideoFrameRateDetected(24.0f))
        assertEquals(3, window.activeModeId)

        // Episode switch -> immediate restore before unknown frame rate arrives (P2-02).
        ctrl.onMediaLoadStarted()
        assertEquals(1, window.activeModeId)
        assertNull(ctrl.onVideoFrameRateDetected(-1f))
        assertEquals(1, window.activeModeId)

        // Any playback error (including exhausted network reconnect) releases AFR match (P2-C).
        assertEquals(24.0f, ctrl.onVideoFrameRateDetected(24.0f))
        assertEquals(3, window.activeModeId)
        ctrl.onPlaybackError()
        assertEquals(1, window.activeModeId)
        assertFalse(ctrl.hasPendingRestore())
    }

    @Test
    fun api29SurfaceRecreationReappliesMatchedFrameRateAndFailedWindowRestoreRetries() {
        val window = FakeWindowAdapter(tvModes, initialModeId = 1)
        val surfaceA = FakeSurfaceHandle()
        val surfaceB = FakeSurfaceHandle()
        val ctrl = AndroidFrameRateSurfaceController(window, apiLevel = 29)
        ctrl.setEnabled(true)
        ctrl.attachSurface(surfaceA)

        assertEquals(23.976f, ctrl.onVideoFrameRateDetected(23.976f))
        assertEquals(4, window.activeModeId)

        // Detach restores 60Hz; re-attaching a recreated Surface on API 29 re-applies 23.976Hz (P2-03).
        assertTrue(ctrl.detachSurface(surfaceA, surfaceDestroyed = true))
        assertEquals(1, window.activeModeId)
        assertEquals(23.976f, ctrl.attachSurface(surfaceB))
        assertEquals(4, window.activeModeId)

        // Failed restore keeps pending state so onStop() retry restores 60Hz.
        window.failModeSwitchOnce = true
        assertFalse(ctrl.clearSession())
        assertTrue(ctrl.hasPendingRestore())
        assertTrue(ctrl.clearSession())
        assertFalse(ctrl.hasPendingRestore())
        assertEquals(1, window.activeModeId)
    }

    @Test
    fun api30DetachPreservesValidSurfaceOnFailedRestoreSoOnStopRetrySucceedsAndRecreateReapplies() {
        val window = FakeWindowAdapter(tvModes, initialModeId = 1)
        val surfaceA = FakeSurfaceHandle()
        val surfaceB = FakeSurfaceHandle()
        val ctrl = AndroidFrameRateSurfaceController(window, apiLevel = 30)
        ctrl.setEnabled(true)
        ctrl.attachSurface(surfaceA)

        assertEquals(23.976f, ctrl.onVideoFrameRateDetected(23.976f))
        assertEquals(listOf(23.976f to true), surfaceA.calls)

        // Detach (not destroyed) while setFrameRate(0f) transiently fails -> MUST keep surfaceA handle (P2-D)!
        surfaceA.failNextSetCount = 1
        assertFalse(ctrl.detachSurface(surfaceA, surfaceDestroyed = false))
        assertTrue(ctrl.hasPendingRestore())

        // Subsequent onStop() / restoreOriginalMode() retries on the retained valid surfaceA and succeeds!
        assertTrue(ctrl.clearSession())
        assertFalse(ctrl.hasPendingRestore())
        assertEquals(0f to false, surfaceA.calls.last())

        // Attaching a recreated surfaceB re-applies once new frame rate arrives; surfaceDestroyed releases cleanly.
        ctrl.attachSurface(surfaceB)
        assertEquals(24.0f, ctrl.onVideoFrameRateDetected(24.0f))
        assertEquals(listOf(24.0f to true), surfaceB.calls)

        surfaceB.isValid = false
        assertTrue(ctrl.detachSurface(surfaceB, surfaceDestroyed = true))
        assertFalse(ctrl.hasPendingRestore())
    }

    @Test
    fun api30RebindingSurfaceBAfterDoubleFailedResetOnSurfaceAStillRetainsAndRestoresBoth() {
        val window = FakeWindowAdapter(tvModes, initialModeId = 1)
        val surfaceA = FakeSurfaceHandle()
        val surfaceB = FakeSurfaceHandle()
        val ctrl = AndroidFrameRateSurfaceController(window, apiLevel = 30)
        ctrl.setEnabled(true)
        ctrl.attachSurface(surfaceA)

        // 1. Apply 23.976Hz on Surface A.
        assertEquals(23.976f, ctrl.onVideoFrameRateDetected(23.976f))
        assertEquals(listOf(23.976f to true), surfaceA.calls)

        // 2. Fail reset on Surface A TWICE consecutively (detach + attach B) (P2-01).
        surfaceA.failNextSetCount = 2
        assertFalse(ctrl.detachSurface(surfaceA, surfaceDestroyed = false))
        assertTrue(ctrl.hasPendingRestore())

        // 3. Rebind Surface B while A's second reset also fails -> B gets 23.976Hz AND A stays tracked!
        assertEquals(23.976f, ctrl.attachSurface(surfaceB))
        assertEquals(listOf(23.976f to true), surfaceB.calls)
        assertTrue(ctrl.hasPendingRestore())

        // 4. Subsequent clearSession() / onStop() resets BOTH still-valid Surface A and Surface B to 0f!
        assertTrue(ctrl.clearSession())
        assertFalse(ctrl.hasPendingRestore())
        assertEquals(0f to false, surfaceA.calls.last())
        assertEquals(0f to false, surfaceB.calls.last())
    }

    @Test
    fun media3FailureClassifierStratifiesDecoderAudioContainerLinkAndSubtitleErrors() {
        assertEquals(
            PlaybackFailureCategory.DECODER_UNSUPPORTED,
            classifyMedia3FailureCategory(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED),
        )
        assertEquals(
            PlaybackFailureCategory.AUDIO_SINK,
            classifyMedia3FailureCategory(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED),
        )
        assertEquals(
            PlaybackFailureCategory.CONTAINER_DEMUX,
            classifyMedia3FailureCategory(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED),
        )
        assertEquals(
            PlaybackFailureCategory.LINK_EXPIRED,
            classifyMedia3FailureCategory(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                httpStatusCode = 403,
            ),
        )
        assertEquals(
            PlaybackFailureCategory.NETWORK_HTTP,
            classifyMedia3FailureCategory(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                httpStatusCode = 502,
            ),
        )
        assertEquals(
            PlaybackFailureCategory.SUBTITLE_RENDER,
            classifyMedia3FailureCategory(
                errorCode = PlaybackException.ERROR_CODE_UNSPECIFIED,
                causeClassName = "io.github.peerless2012.ass.AssSubtitleException",
                causeMessage = "libass render failed",
            ),
        )
    }
}
