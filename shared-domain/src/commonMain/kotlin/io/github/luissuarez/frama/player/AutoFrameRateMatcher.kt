package io.github.luissuarez.frama.player

import kotlin.math.abs

data class DisplayRefreshMode(
    val modeId: Int,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val refreshRateHz: Float,
)

enum class FrameRateMatchStrategy {
    EXACT,
    INTEGER_MULTIPLE,
    NEAREST_CINEMA_CADENCE,
}

data class FrameRateMatchDecision(
    val targetMode: DisplayRefreshMode,
    val strategy: FrameRateMatchStrategy,
    val deltaHz: Float,
    val requiresModeSwitch: Boolean,
)

/**
 * Pure Kotlin Auto Frame Rate (AFR) matching algorithm shared across Android TV generations:
 * - Strictly locks to the current physical resolution (never downgrades 4K to 1080p for Hz).
 * - Prefers exact cadence match (e.g. 23.976fps -> 23.98Hz, 24fps -> 24Hz, 25fps -> 25Hz).
 * - Next prefers clean integer multiples (e.g. 24fps -> 48Hz/120Hz, 25fps -> 50Hz/100Hz, 30fps -> 60Hz/120Hz).
 * - Finally allows tight cinema cadence fallback (e.g. 23.976fps -> 24.00Hz on TVs lacking fractional mode)
 *   to eliminate 3:2 pulldown judder when no fractional mode is advertised.
 */
object AutoFrameRateMatcher {
    private const val MIN_VALID_FPS = 12.0f
    private const val MAX_VALID_FPS = 120.0f
    private const val MIN_DISPLAY_HZ = 20.0f
    private const val EXACT_TOLERANCE_HZ = 0.12f
    private const val CINEMA_FALLBACK_TOLERANCE_HZ = 0.50f
    private const val MAX_INTEGER_MULTIPLIER = 5

    fun normalizeSurfaceFrameRateHz(videoFps: Float): Float? {
        if (!videoFps.isFinite() || videoFps < MIN_VALID_FPS || videoFps > MAX_VALID_FPS) {
            return null
        }
        return videoFps
    }

    fun pickBestMode(
        videoFps: Float,
        currentMode: DisplayRefreshMode,
        supportedModes: List<DisplayRefreshMode>,
    ): FrameRateMatchDecision? {
        val validFps = normalizeSurfaceFrameRateHz(videoFps) ?: return null
        val sameResModes = supportedModes.filter { mode ->
            mode.physicalWidth == currentMode.physicalWidth &&
                mode.physicalHeight == currentMode.physicalHeight &&
                mode.refreshRateHz.isFinite() &&
                mode.refreshRateHz >= MIN_DISPLAY_HZ
        }
        if (sameResModes.isEmpty()) return null

        // 1. Exact refresh rate match (<= 0.12 Hz difference distinguishes 23.976 vs 24.000).
        val exactCandidates = sameResModes
            .map { mode -> mode to abs(mode.refreshRateHz - validFps) }
            .filter { (_, delta) -> delta <= EXACT_TOLERANCE_HZ }
            .sortedWith(
                compareBy<Pair<DisplayRefreshMode, Float>>(
                    { it.second },
                    { if (it.first.modeId == currentMode.modeId) 0 else 1 },
                ),
            )
        exactCandidates.firstOrNull()?.let { (mode, delta) ->
            return FrameRateMatchDecision(
                targetMode = mode,
                strategy = FrameRateMatchStrategy.EXACT,
                deltaHz = delta,
                requiresModeSwitch = mode.modeId != currentMode.modeId,
            )
        }

        // 2. Clean integer multiple match (e.g., 24 -> 48/72/120Hz, 25 -> 50/100Hz, 30 -> 60/120Hz).
        data class MultipleCandidate(
            val mode: DisplayRefreshMode,
            val multiplier: Int,
            val normalizedDelta: Float,
            val rawDelta: Float,
        )

        val multipleCandidates = buildList {
            for (mode in sameResModes) {
                for (k in 2..MAX_INTEGER_MULTIPLIER) {
                    val expected = validFps * k
                    val rawDelta = abs(mode.refreshRateHz - expected)
                    val perFrameDelta = abs(mode.refreshRateHz / k - validFps)
                    if (perFrameDelta <= EXACT_TOLERANCE_HZ) {
                        add(MultipleCandidate(mode, k, perFrameDelta, rawDelta))
                    }
                }
            }
        }.sortedWith(
            compareBy<MultipleCandidate>(
                { it.normalizedDelta },
                { if (it.mode.modeId == currentMode.modeId) 0 else 1 },
                { it.multiplier },
            ),
        )
        multipleCandidates.firstOrNull()?.let { best ->
            return FrameRateMatchDecision(
                targetMode = best.mode,
                strategy = FrameRateMatchStrategy.INTEGER_MULTIPLE,
                deltaHz = best.rawDelta,
                requiresModeSwitch = best.mode.modeId != currentMode.modeId,
            )
        }

        // 3. Cinema cadence fallback (e.g. 23.976fps on a TV advertising only 24.00Hz or 48.00Hz/120.00Hz).
        val cadenceCandidates = buildList {
            for (mode in sameResModes) {
                for (k in 1..MAX_INTEGER_MULTIPLIER) {
                    val perFrameDelta = abs(mode.refreshRateHz / k - validFps)
                    if (perFrameDelta <= CINEMA_FALLBACK_TOLERANCE_HZ) {
                        add(MultipleCandidate(mode, k, perFrameDelta, abs(mode.refreshRateHz - validFps * k)))
                    }
                }
            }
        }.sortedWith(
            compareBy<MultipleCandidate>(
                { it.normalizedDelta },
                { it.multiplier },
                { if (it.mode.modeId == currentMode.modeId) 0 else 1 },
            ),
        )
        return cadenceCandidates.firstOrNull()?.let { best ->
            FrameRateMatchDecision(
                targetMode = best.mode,
                strategy = FrameRateMatchStrategy.NEAREST_CINEMA_CADENCE,
                deltaHz = best.rawDelta,
                requiresModeSwitch = best.mode.modeId != currentMode.modeId,
            )
        }
    }
}
