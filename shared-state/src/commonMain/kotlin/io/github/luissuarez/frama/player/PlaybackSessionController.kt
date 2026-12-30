package io.github.luissuarez.frama.player

import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.PlaybackEventInput
import io.github.luissuarez.frama.domain.PlaybackEventKind
import io.github.luissuarez.frama.domain.PlaybackFailureSampleInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pure Kotlin idempotent playback session coordinator for UI/lifecycle boundaries.
 *
 * Guarantees:
 * - Captures live position BEFORE releasing the native PlayerEngine.
 * - Serializes Start -> Progress/Paused/Seeked -> Stopped so Emby never receives Stopped before Start.
 * - Sends at most ONE `STOPPED` event per `playSessionId` even across ENDED -> Back -> ON_STOP -> Dispose.
 * - Uses an app-owned CoroutineScope + NonCancellable so screen dismissal never drops final progress.
 */
class PlaybackSessionController(
    private val repository: EmbyRepository,
    private val engine: PlayerEngine,
    private val appScope: CoroutineScope,
    private val diagnosticRetryDelaysMs: List<Long> = DEFAULT_DIAGNOSTIC_RETRY_DELAYS_MS,
) {
    private var activePlan: PlaybackPlan? = null
    private var stoppedReported = false
    private var revokedRelaySessionId: String? = null
    private var lastKnownPositionMs: Long = 0L
    private var lastEventJob: Job? = null
    private val failureReportMutex = Mutex()
    private val inFlightFailureReportIds = LinkedHashSet<Long>()
    private val recordedFailureReportIds = LinkedHashSet<Long>()
    private val activeDiagnosticJobs = MutableStateFlow<Set<Job>>(emptySet())

    @Volatile
    private var diagnosticsClosed: Boolean = false

    @Volatile
    var lastFinalizationJob: Job? = null
        private set

    @Volatile
    private var lastFinalizedSessionKey: String? = null

    @Volatile
    private var lastFinalizedPositionMs: Long? = null

    private fun sessionKeyOf(plan: PlaybackPlan): String =
        plan.clientSessionId.trim().ifEmpty { plan.playSessionId }

    /**
     * Resolve playback through `appScope` so that if the caller UI coroutine is cancelled
     * while Rust/UniFFI `resolve_playback` is still in-flight, any minted loopback relay
     * handles are automatically revoked once the orphan plan completes (P2-01).
     */
    suspend fun resolvePlaybackManaged(
        itemId: String,
        mediaSourceId: String? = null,
        maxBitrateBps: Long? = null,
    ): PlaybackPlan {
        val deferred = appScope.async {
            if (maxBitrateBps != null) {
                repository.resolvePlaybackWithOptions(
                    itemId = itemId,
                    mediaSourceId = mediaSourceId,
                    maxBitrateBps = maxBitrateBps,
                )
            } else {
                repository.resolvePlayback(itemId, mediaSourceId)
            }
        }
        return try {
            deferred.await()
        } catch (ce: CancellationException) {
            appScope.launch {
                withContext(NonCancellable) {
                    runCatching { deferred.await() }.getOrNull()?.let(::revokeDiscardedPlan)
                }
            }
            throw ce
        }
    }

    /**
     * Immediately revoke loopback relay grants for a resolved plan that was discarded before
     * reaching `startSession` (e.g. rapid episode switch or host backgrounding).
     */
    fun revokeDiscardedPlan(plan: PlaybackPlan) {
        val cid = plan.clientSessionId.trim()
        if (cid.isEmpty()) return
        appScope.launch {
            withContext(NonCancellable) {
                runCatching { repository.revokePlaybackRelay(cid) }
            }
        }
    }

    fun startSession(
        plan: PlaybackPlan,
        startPositionMs: Long,
        autoPlay: Boolean = true,
    ) {
        val prev = activePlan
        val nextCid = plan.clientSessionId.trim()
        val prevCidToRevoke = prev?.clientSessionId
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != nextCid && it != revokedRelaySessionId }
        if (prev != null && !stoppedReported) {
            finishSession(releaseEngine = false)
        }
        val clampedStart = startPositionMs.coerceAtLeast(0L)
        activePlan = plan
        stoppedReported = false
        revokedRelaySessionId = null
        lastFinalizedSessionKey = null
        lastFinalizedPositionMs = null
        lastKnownPositionMs = clampedStart

        engine.load(plan, clampedStart, autoPlay = autoPlay)
        if (prevCidToRevoke != null) {
            appScope.launch {
                withContext(NonCancellable) {
                    runCatching { repository.revokePlaybackRelay(prevCidToRevoke) }
                }
            }
        }
        enqueueEvent(plan, PlaybackEventKind.START, clampedStart, isPaused = !autoPlay)
    }

    /**
     * Hot-reload the native player with an updated [PlaybackPlan] (for example after attaching or
     * removing a local external subtitle) WITHOUT finalizing the active cloud session or re-emitting
     * a duplicate START on the same `clientSessionId`. Returns `true` when hot-reloaded in-place,
     * or `false` if no active non-terminated session matches and the caller should resolve a fresh session.
     */
    fun reloadActivePlan(
        plan: PlaybackPlan,
        startPositionMs: Long,
        autoPlay: Boolean = true,
    ): Boolean {
        val prev = activePlan ?: return false
        if (stoppedReported) return false
        val prevCid = prev.clientSessionId.trim()
        val nextCid = plan.clientSessionId.trim()
        if (prevCid.isEmpty() || prevCid != nextCid || prev.playSessionId != plan.playSessionId) {
            return false
        }
        val clampedStart = startPositionMs.coerceAtLeast(0L)
        activePlan = plan
        lastKnownPositionMs = clampedStart
        engine.load(plan, clampedStart, autoPlay = autoPlay)
        return true
    }

    fun reportPeriodicProgress(isPaused: Boolean) {
        val plan = activePlan ?: return
        if (stoppedReported) return
        val pos = captureLivePosition()
        enqueueEvent(plan, PlaybackEventKind.PROGRESS, pos, isPaused = isPaused)
    }

    fun reportPaused(isPaused: Boolean) {
        val plan = activePlan ?: return
        if (stoppedReported) return
        val pos = captureLivePosition()
        enqueueEvent(plan, PlaybackEventKind.PAUSED, pos, isPaused = isPaused)
    }

    fun reportSeeked(targetPositionMs: Long, isPaused: Boolean) {
        val plan = activePlan ?: return
        if (stoppedReported) return
        val clamped = targetPositionMs.coerceAtLeast(0L)
        lastKnownPositionMs = clamped
        enqueueEvent(plan, PlaybackEventKind.SEEKED, clamped, isPaused = isPaused)
    }

    /**
     * Idempotently finalize the active playback session.
     * Returns the captured position in ms so callers (e.g. ON_STOP -> ON_START) can resume accurately.
     */
    fun finishSession(releaseEngine: Boolean): Long {
        val captured = captureLivePosition()
        val plan = activePlan
        val planKey = plan?.let(::sessionKeyOf)
        if (plan != null && !stoppedReported) {
            stoppedReported = true
            lastFinalizedSessionKey = planKey
            lastFinalizedPositionMs = captured
            lastFinalizationJob = enqueueEvent(
                plan = plan,
                kind = PlaybackEventKind.STOPPED,
                positionMs = captured,
                isPaused = true,
            )
        }
        if (releaseEngine) {
            engine.release()
            val cidToRevoke = plan?.clientSessionId
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != revokedRelaySessionId }
            if (cidToRevoke != null) {
                revokedRelaySessionId = cidToRevoke
                val prevFinalization = lastFinalizationJob
                lastFinalizationJob = appScope.launch {
                    withContext(NonCancellable) {
                        // Revoke loopback relay grants immediately after engine.release() without
                        // blocking on remote STOPPED HTTP latency, then await prior STOPPED job.
                        runCatching { repository.revokePlaybackRelay(cidToRevoke) }
                        prevFinalization?.join()
                    }
                }
            }
        }
        return if (planKey != null && lastFinalizedSessionKey == planKey) {
            lastFinalizedPositionMs ?: captured
        } else {
            captured
        }
    }

    /**
     * Abandon the active playback session WITHOUT emitting a `STOPPED(pos)` report — used when
     * the user explicitly marks the currently active item/series as watched so periodic heartbeats,
     * background pauses, or exiting the player never overwrite the manual "Watched" status with a
     * stale mid-video resume timestamp.
     */
    fun abandonSessionAfterManualPlayed(releaseEngine: Boolean = false) {
        val plan = activePlan
        stoppedReported = true
        lastFinalizedSessionKey = null
        lastFinalizedPositionMs = null
        if (releaseEngine) {
            engine.release()
            val cidToRevoke = plan?.clientSessionId
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != revokedRelaySessionId }
            if (cidToRevoke != null) {
                revokedRelaySessionId = cidToRevoke
                lastFinalizationJob = appScope.launch {
                    withContext(NonCancellable) {
                        runCatching { repository.revokePlaybackRelay(cidToRevoke) }
                    }
                }
            }
        }
    }

    /**
     * Return the finalized position captured for [plan], even when host `onStop()`
     * finalized the session before Compose observed `HostLifecycleEvent.STOPPED`.
     */
    fun capturedPositionForPlan(plan: PlaybackPlan): Long? =
        if (lastFinalizedSessionKey == sessionKeyOf(plan)) lastFinalizedPositionMs else null

    /**
     * Wait briefly for the in-flight STOPPED report (and any preceding serialized events) to settle
     * so subsequent Detail/Home reloads observe the updated resume timestamp from Emby.
     */
    suspend fun awaitFinalization(timeoutMs: Long = 2_000L) {
        val pending = lastFinalizationJob ?: return
        withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
            pending.join()
        }
    }

    fun currentActivePlan(): PlaybackPlan? = activePlan

    fun isSessionTerminated(): Boolean = stoppedReported || activePlan == null

    /**
     * Persist a sanitized playback failure sample on the long-lived `appScope` with cancellable
     * bounded retries for transient storage errors (P2-E / P2-02).
     * Retries and backoff delays honor cancellation cleanly so `shutdownDiagnostics()` guarantees
     * zero repository calls after store teardown; only in-memory bookkeeping runs under NonCancellable.
     */
    fun recordPlaybackFailureManaged(
        reportId: Long,
        input: PlaybackFailureSampleInput,
    ): Job {
        if (diagnosticsClosed) {
            return Job().apply { cancel() }
        }
        var launchedJob: Job? = null
        val job = appScope.launch(start = CoroutineStart.LAZY) {
            val shouldSend = failureReportMutex.withLock {
                if (diagnosticsClosed ||
                    reportId in recordedFailureReportIds ||
                    reportId in inFlightFailureReportIds
                ) {
                    false
                } else {
                    inFlightFailureReportIds.add(reportId)
                    true
                }
            }
            if (!shouldSend) return@launch
            var succeeded = false
            try {
                val totalAttempts = 1 + diagnosticRetryDelaysMs.size
                for (attemptIdx in 0 until totalAttempts) {
                    if (diagnosticsClosed) break
                    try {
                        repository.recordPlaybackFailureSample(input)
                        succeeded = true
                        break
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        val nextDelay = diagnosticRetryDelaysMs.getOrNull(attemptIdx) ?: break
                        if (diagnosticsClosed) break
                        if (nextDelay > 0L) {
                            delay(nextDelay)
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    failureReportMutex.withLock {
                        inFlightFailureReportIds.remove(reportId)
                        if (succeeded) {
                            recordedFailureReportIds.add(reportId)
                            while (recordedFailureReportIds.size > MAX_TRACKED_FAILURE_IDS) {
                                val oldest = recordedFailureReportIds.firstOrNull() ?: break
                                recordedFailureReportIds.remove(oldest)
                            }
                        }
                    }
                }
            }
        }
        launchedJob = job
        activeDiagnosticJobs.update { it + job }
        job.invokeOnCompletion {
            launchedJob?.let { completed ->
                activeDiagnosticJobs.update { it - completed }
            }
        }
        job.start()
        return job
    }

    /**
     * Bounded wait for any in-flight playback diagnostic writes without closing submission.
     */
    suspend fun awaitPendingDiagnostics(timeoutMs: Long = 1_500L) {
        withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
            while (true) {
                val snapshot = activeDiagnosticJobs.value
                if (snapshot.isEmpty()) break
                snapshot.forEach { it.join() }
            }
        }
    }

    /**
     * Stop accepting new diagnostic samples, wait up to [timeoutMs] for in-flight writes, then
     * cancel and join any remaining backoff/retry jobs so NO repository call can ever execute
     * after `repository.close()` during Activity teardown (P2-02).
     */
    suspend fun shutdownDiagnostics(timeoutMs: Long = 1_000L) {
        diagnosticsClosed = true
        awaitPendingDiagnostics(timeoutMs)
        val remaining = activeDiagnosticJobs.value
        remaining.forEach { it.cancel() }
        remaining.forEach { it.join() }
    }

    private fun captureLivePosition(): Long {
        val live = engine.currentPositionMs().coerceAtLeast(0L)
        if (live > 0L || lastKnownPositionMs == 0L) {
            lastKnownPositionMs = live
        }
        return lastKnownPositionMs
    }

    private fun enqueueEvent(
        plan: PlaybackPlan,
        kind: PlaybackEventKind,
        positionMs: Long,
        isPaused: Boolean,
    ): Job {
        val previous = lastEventJob
        val next = appScope.launch {
            withContext(NonCancellable) {
                previous?.join()
                runCatching {
                    repository.reportPlaybackEvent(
                        PlaybackEventInput(
                            itemId = plan.itemId,
                            mediaSourceId = plan.mediaSourceId,
                            playSessionId = plan.playSessionId,
                            kind = kind,
                            positionMs = positionMs,
                            isPaused = isPaused,
                            serverId = plan.serverId,
                            clientSessionId = plan.clientSessionId.trim().ifEmpty { null },
                        ),
                    )
                }
            }
        }
        lastEventJob = next
        return next
    }

    private companion object {
        const val MAX_TRACKED_FAILURE_IDS = 256
        val DEFAULT_DIAGNOSTIC_RETRY_DELAYS_MS = listOf(250L, 750L)
    }
}
