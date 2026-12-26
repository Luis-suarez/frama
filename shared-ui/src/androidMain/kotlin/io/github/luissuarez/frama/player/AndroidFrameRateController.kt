package io.github.luissuarez.frama.player

import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.Window
import kotlin.math.abs

/**
 * Identity-preserving abstraction over an Android `Surface` so real attach/detach/destroy/retry
 * ordering can be tested faithfully on JVM without mocking Android framework classes (P2-D).
 */
internal interface ManagedSurfaceHandle {
    val identity: Any
    val isValid: Boolean
    fun setFrameRate(frameRateHz: Float, seamlessOnly: Boolean): Boolean
}

internal interface FrameRateWindowAdapter {
    fun currentDisplayMode(): DisplayRefreshMode?
    fun supportedDisplayModes(): List<DisplayRefreshMode>
    fun setPreferredDisplayModeId(modeId: Int): Boolean
}

/**
 * Stateful AFR controller handling BOTH window display mode (API 28-29 Sony) and surface frame
 * rate hints (API 30+ TCL) with exact Surface identity preservation for failed-restore retries:
 * - Preserves `originalModeId` across consecutive episodes until `restore()` succeeds.
 * - On `detachSurface(handle, surfaceDestroyed = false)`: if `handle.isValid` and resetting the
 *   surface frame rate fails, KEEPS the surface reference armed so subsequent `restoreOriginalMode()`
 *   / `MainActivity.onStop()` retries succeed instead of failing on a null surface (P2-D).
 * - On `detachSurface(handle, surfaceDestroyed = true)`: attempts best-effort reset and releases
 *   the destroyed surface reference cleanly (while preserving API 28-29 window mode retry state if needed).
 * - On media switch, unknown/unmatched frame rate, or ANY playback error: immediately releases
 *   active AFR matching so errors / retry exhaustion never leave the TV stranded at 24Hz (P2-C).
 */
internal class AndroidFrameRateSurfaceController(
    private val windowAdapter: FrameRateWindowAdapter,
    private val apiLevel: Int,
) {
    private var enabled: Boolean = false
    private var originalModeId: Int? = null
    private var appliedModeId: Int? = null
    private var activeSurface: ManagedSurfaceHandle? = null
    private var appliedSurfaceFps: Float? = null
    private var appliedActiveSurfaceIdentity: Any? = null
    private val pendingResetSurfaces = mutableListOf<ManagedSurfaceHandle>()
    private var lastVideoFps: Float? = null

    fun isEnabled(): Boolean = enabled

    fun hasPendingRestore(): Boolean =
        pendingResetSurfaces.any { it.isValid } ||
            appliedSurfaceFps != null ||
            originalModeId != null ||
            appliedModeId != null

    fun setEnabled(enable: Boolean): Float? {
        if (enabled == enable) return currentMatchedRefreshHz()
        enabled = enable
        if (!enable) {
            restore()
            return null
        }
        val fps = lastVideoFps ?: return null
        return onVideoFrameRateDetected(fps)
    }

    fun attachSurface(handle: ManagedSurfaceHandle?): Float? {
        // Attempt to reset any previously applied surfaces with different identity, retaining any
        // still-valid surface whose reset fails so later restore()/onStop() never loses track (P2-01).
        if (apiLevel >= Build.VERSION_CODES.R) {
            resetPendingSurfacesExcept(excludeIdentity = handle?.identity)
        }
        activeSurface = handle
        if (handle == null) return null
        val fps = lastVideoFps
        if (!enabled || fps == null) return null
        if (apiLevel >= Build.VERSION_CODES.R) {
            if (appliedActiveSurfaceIdentity !== handle.identity) {
                appliedActiveSurfaceIdentity = null
                appliedSurfaceFps = null
            }
        } else {
            appliedModeId = null
        }
        return onVideoFrameRateDetected(fps)
    }

    fun detachSurface(handle: ManagedSurfaceHandle?, surfaceDestroyed: Boolean): Boolean {
        val targetIdentity = handle?.identity
        val matchesActive = targetIdentity == null || activeSurface?.identity === targetIdentity
        val matchesPending = targetIdentity == null || pendingResetSurfaces.any { it.identity === targetIdentity }
        if (!matchesActive && !matchesPending) {
            return true
        }
        if (surfaceDestroyed) {
            // Best-effort reset before Surface teardown; once destroyed by system, remove ONLY this
            // surface's identity so any other live pending surfaces stay tracked.
            if (apiLevel >= Build.VERSION_CODES.R) {
                val iter = pendingResetSurfaces.iterator()
                while (iter.hasNext()) {
                    val s = iter.next()
                    if (targetIdentity == null || s.identity === targetIdentity) {
                        if (s.isValid) {
                            s.setFrameRate(0f, seamlessOnly = false)
                        }
                        iter.remove()
                    }
                }
                if (targetIdentity == null || appliedActiveSurfaceIdentity === targetIdentity) {
                    appliedActiveSurfaceIdentity = null
                    appliedSurfaceFps = null
                }
            }
            if (matchesActive) {
                activeSurface = null
            }
            return restoreWindowModeOnly()
        }

        val restored = restore()
        val stillValid = (handle ?: activeSurface)?.isValid == true
        // Retain active surface if valid and restore failed so onStop() can retry (P2-D).
        if (restored || !stillValid) {
            if (matchesActive) {
                activeSurface = null
            }
            if (!stillValid && targetIdentity != null) {
                pendingResetSurfaces.removeAll { it.identity === targetIdentity }
                if (appliedActiveSurfaceIdentity === targetIdentity) {
                    appliedActiveSurfaceIdentity = null
                    appliedSurfaceFps = null
                }
            }
        }
        return restored
    }

    fun onMediaLoadStarted() {
        lastVideoFps = null
        if (hasPendingRestore()) {
            restore()
        }
    }

    fun onPlaybackError() {
        lastVideoFps = null
        if (hasPendingRestore()) {
            restore()
        }
    }

    fun onVideoFrameRateDetected(videoFps: Float): Float? {
        val validFps = AutoFrameRateMatcher.normalizeSurfaceFrameRateHz(videoFps)
        if (validFps == null) {
            lastVideoFps = null
            if (hasPendingRestore()) {
                restore()
            }
            return null
        }
        lastVideoFps = validFps
        if (!enabled) return null

        val currentMode = windowAdapter.currentDisplayMode()
        val supportedModes = windowAdapter.supportedDisplayModes()
        val decision = if (currentMode != null && supportedModes.isNotEmpty()) {
            AutoFrameRateMatcher.pickBestMode(validFps, currentMode, supportedModes)
        } else {
            null
        }

        if (apiLevel >= Build.VERSION_CODES.R) {
            val surface = activeSurface
            if (surface != null && surface.isValid) {
                val prev = appliedSurfaceFps
                val sameSurface = appliedActiveSurfaceIdentity === surface.identity
                if (!sameSurface || prev == null || abs(prev - validFps) > 0.01f) {
                    if (surface.setFrameRate(validFps, seamlessOnly = true)) {
                        appliedActiveSurfaceIdentity = surface.identity
                        appliedSurfaceFps = validFps
                        if (pendingResetSurfaces.none { it.identity === surface.identity }) {
                            pendingResetSurfaces.add(surface)
                        }
                    }
                }
            }
            return decision?.targetMode?.refreshRateHz ?: validFps
        }

        // Android 9 / 10 (API 28-29): explicit preferredDisplayModeId with original mode capture.
        if (currentMode == null || decision == null) {
            if (hasPendingRestore()) {
                restore()
            }
            return null
        }
        if (appliedModeId == decision.targetMode.modeId) {
            return decision.targetMode.refreshRateHz
        }
        if (decision.requiresModeSwitch) {
            val capturedOrigin = originalModeId ?: currentMode.modeId
            val switched = windowAdapter.setPreferredDisplayModeId(decision.targetMode.modeId)
            if (switched) {
                if (originalModeId == null) {
                    originalModeId = capturedOrigin
                }
                appliedModeId = decision.targetMode.modeId
                return decision.targetMode.refreshRateHz
            }
            return currentMode.refreshRateHz
        } else if (appliedModeId != null && originalModeId == decision.targetMode.modeId) {
            if (windowAdapter.setPreferredDisplayModeId(decision.targetMode.modeId)) {
                appliedModeId = null
                originalModeId = null
            }
        }
        return decision.targetMode.refreshRateHz
    }

    fun restore(): Boolean {
        var allRestored = true
        if (apiLevel >= Build.VERSION_CODES.R) {
            if (!resetPendingSurfacesExcept(excludeIdentity = null)) {
                allRestored = false
            }
            if (pendingResetSurfaces.isEmpty()) {
                appliedSurfaceFps = null
                appliedActiveSurfaceIdentity = null
            } else if (appliedActiveSurfaceIdentity != null &&
                pendingResetSurfaces.none { it.identity === appliedActiveSurfaceIdentity }
            ) {
                appliedActiveSurfaceIdentity = null
                appliedSurfaceFps = null
            }
        }
        if (!restoreWindowModeOnly()) {
            allRestored = false
        }
        return allRestored
    }

    private fun resetPendingSurfacesExcept(excludeIdentity: Any?): Boolean {
        var allReset = true
        val iter = pendingResetSurfaces.iterator()
        while (iter.hasNext()) {
            val s = iter.next()
            if (excludeIdentity != null && s.identity === excludeIdentity) continue
            when {
                !s.isValid -> iter.remove()
                s.setFrameRate(0f, seamlessOnly = false) -> iter.remove()
                else -> allReset = false
            }
        }
        return allReset
    }

    fun clearSession(): Boolean {
        lastVideoFps = null
        return restore()
    }

    private fun restoreWindowModeOnly(): Boolean {
        val orig = originalModeId
        if (orig != null || appliedModeId != null) {
            return if (windowAdapter.setPreferredDisplayModeId(orig ?: 0)) {
                originalModeId = null
                appliedModeId = null
                true
            } else {
                false
            }
        }
        return true
    }

    private fun currentMatchedRefreshHz(): Float? {
        if (!enabled) return null
        return appliedSurfaceFps ?: windowAdapter.currentDisplayMode()?.refreshRateHz
    }
}

private class AndroidSurfaceHandle(
    private val surface: Surface,
) : ManagedSurfaceHandle {
    override val identity: Any get() = surface
    override val isValid: Boolean get() = runCatching { surface.isValid }.getOrDefault(false)

    override fun setFrameRate(frameRateHz: Float, seamlessOnly: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (!isValid) return false
        return runCatching {
            val compatibility = if (frameRateHz <= 0f) {
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
            } else {
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val strategy = if (seamlessOnly && frameRateHz > 0f) {
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                } else {
                    Surface.CHANGE_FRAME_RATE_ALWAYS
                }
                surface.setFrameRate(frameRateHz, compatibility, strategy)
            } else {
                surface.setFrameRate(frameRateHz, compatibility)
            }
            true
        }.getOrDefault(false)
    }
}

/**
 * Android TV window/surface AFR controller injected from MainActivity into Media3PlayerEngine.
 * Always called on the main thread.
 */
class AndroidFrameRateController(
    private val windowProvider: () -> Window?,
) {
    private val windowAdapter = object : FrameRateWindowAdapter {
        private fun currentDisplay(): Display? {
            val window = windowProvider() ?: return null
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.context.display
            } else {
                @Suppress("DEPRECATION")
                window.windowManager.defaultDisplay
            }
        }

        override fun currentDisplayMode(): DisplayRefreshMode? = runCatching {
            val mode = currentDisplay()?.mode ?: return@runCatching null
            DisplayRefreshMode(
                modeId = mode.modeId,
                physicalWidth = mode.physicalWidth,
                physicalHeight = mode.physicalHeight,
                refreshRateHz = mode.refreshRate,
            )
        }.getOrNull()

        override fun supportedDisplayModes(): List<DisplayRefreshMode> = runCatching {
            currentDisplay()?.supportedModes?.map { mode ->
                DisplayRefreshMode(
                    modeId = mode.modeId,
                    physicalWidth = mode.physicalWidth,
                    physicalHeight = mode.physicalHeight,
                    refreshRateHz = mode.refreshRate,
                )
            }.orEmpty()
        }.getOrDefault(emptyList())

        override fun setPreferredDisplayModeId(modeId: Int): Boolean = runCatching {
            val window = windowProvider() ?: return@runCatching false
            val lp = window.attributes
            if (lp.preferredDisplayModeId != modeId) {
                lp.preferredDisplayModeId = modeId
                window.attributes = lp
            }
            true
        }.getOrDefault(false)
    }

    private val controller = AndroidFrameRateSurfaceController(
        windowAdapter = windowAdapter,
        apiLevel = Build.VERSION.SDK_INT,
    )

    fun attachSurface(surface: Surface?): Float? =
        controller.attachSurface(surface?.let(::AndroidSurfaceHandle))

    fun detachSurface(surface: Surface?, surfaceDestroyed: Boolean = false) {
        controller.detachSurface(surface?.let(::AndroidSurfaceHandle), surfaceDestroyed = surfaceDestroyed)
    }

    fun setEnabled(enabled: Boolean): Float? = controller.setEnabled(enabled)

    fun onMediaLoadStarted() {
        controller.onMediaLoadStarted()
    }

    fun onPlaybackError() {
        controller.onPlaybackError()
    }

    fun onVideoFrameRateDetected(videoFps: Float): Float? = controller.onVideoFrameRateDetected(videoFps)

    fun restoreOriginalMode() {
        controller.clearSession()
    }
}
