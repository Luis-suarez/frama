package io.github.luissuarez.frama.player

import io.github.luissuarez.frama.domain.AppPreferences
import io.github.luissuarez.frama.domain.AppUpdateInfo
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.EndpointProbeResult
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.domain.FlushOfflineResult
import io.github.luissuarez.frama.domain.HomeData
import io.github.luissuarez.frama.domain.ItemDetail
import io.github.luissuarez.frama.domain.LibraryQuery
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.MediaLibraryView
import io.github.luissuarez.frama.domain.PagedItems
import io.github.luissuarez.frama.domain.PairingSession
import io.github.luissuarez.frama.domain.PlaybackDiagnosticsSummary
import io.github.luissuarez.frama.domain.PlaybackEventInput
import io.github.luissuarez.frama.domain.PlaybackEventKind
import io.github.luissuarez.frama.domain.PlaybackFailureCategory
import io.github.luissuarez.frama.domain.PlaybackFailureSampleInput
import io.github.luissuarez.frama.domain.PlaybackReportResult
import io.github.luissuarez.frama.domain.SeasonInfo
import io.github.luissuarez.frama.domain.ServerAuthContext
import io.github.luissuarez.frama.domain.ServerEndpoint
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerLoginRequest
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.ServerPublicInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackSessionControllerTest {

    @Test
    fun capturesPositionBeforeReleaseAndEmitsStoppedAtMostOnce() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val repo = FakeRecordingRepository(events)
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(repo, engine, this)

        val planA = PlaybackPlan(
            itemId = "m-1",
            title = "Dune",
            streamUrl = "https://emby.test/Videos/m-1/stream",
            playSessionId = "ps-A",
            mediaSourceId = "src-4k",
        )
        controller.startSession(planA, startPositionMs = 30_000L)
        engine.simulatedPositionMs = 145_000L

        // Simulate ENDED -> Back -> ON_STOP -> Dispose firing sequentially.
        val pos1 = controller.finishSession(releaseEngine = true)
        val pos2 = controller.finishSession(releaseEngine = true)
        advanceUntilIdle()

        assertEquals(145_000L, pos1)
        assertEquals(145_000L, pos2)
        assertEquals(2, engine.releaseCount)

        val stoppedEvents = events.filter { it.kind == PlaybackEventKind.STOPPED }
        assertEquals(1, stoppedEvents.size)
        assertEquals("ps-A", stoppedEvents[0].playSessionId)
        assertEquals(145_000L, stoppedEvents[0].positionMs)
    }

    @Test
    fun switchingSourceFinalizesPreviousSessionBeforeStartingNewOne() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val repo = FakeRecordingRepository(events)
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(repo, engine, this)

        val planA = PlaybackPlan("m-1", "Dune", "https://emby.test/a", "ps-A", "src-4k")
        val planB = PlaybackPlan("m-1", "Dune", "https://emby.test/b", "ps-B", "src-1080p")

        controller.startSession(planA, 10_000L)
        engine.simulatedPositionMs = 90_000L
        controller.startSession(planB, 90_000L)
        advanceUntilIdle()

        val stoppedA = events.filter { it.playSessionId == "ps-A" && it.kind == PlaybackEventKind.STOPPED }
        val startB = events.filter { it.playSessionId == "ps-B" && it.kind == PlaybackEventKind.START }
        assertEquals(1, stoppedA.size)
        assertEquals(90_000L, stoppedA[0].positionMs)
        assertEquals(1, startB.size)
        assertEquals(90_000L, startB[0].positionMs)
    }

    @Test
    fun serializesStartBeforeStoppedEvenWhenStartIsSlow() = runTest {
        val completedOrder = mutableListOf<PlaybackEventKind>()
        val repo = DelayedStartRecordingRepository(completedOrder)
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(repo, engine, this)

        val plan = PlaybackPlan("m-2", "Blade Runner", "https://emby.test/b2", "ps-order", "src-1")
        controller.startSession(plan, startPositionMs = 5_000L)
        engine.simulatedPositionMs = 42_000L
        controller.finishSession(releaseEngine = true)
        controller.awaitFinalization(timeoutMs = 2_000L)

        assertEquals(listOf(PlaybackEventKind.START, PlaybackEventKind.STOPPED), completedOrder)
    }

    @Test
    fun forwardsBoundServerAndClientSessionIdAndRecoversPositionAcrossHostOnStopRace() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val repo = FakeRecordingRepository(events)
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(repo, engine, this)

        val plan = PlaybackPlan(
            itemId = "m-race",
            title = "Interstellar",
            streamUrl = "https://emby.test/Videos/m-race/stream",
            playSessionId = "ps-reused",
            mediaSourceId = "src-4k",
            serverId = "srv-a:u1",
            clientSessionId = "frama-sess-1",
        )
        val nextPlanSameRemoteId = plan.copy(clientSessionId = "frama-sess-2")
        controller.startSession(plan, startPositionMs = 20_000L)
        engine.simulatedPositionMs = 315_000L

        // Simulate MainActivity.onStop() finalizing and releasing engine BEFORE Compose collects HOST_STOPPED.
        val finalizedPos = controller.finishSession(releaseEngine = true)
        advanceUntilIdle()

        assertEquals(315_000L, finalizedPos)
        assertEquals(0L, engine.currentPositionMs(), "Engine resets to 0 after release")
        assertEquals(
            315_000L,
            controller.capturedPositionForPlan(plan),
            "Compose HOST_STOPPED must still recover exact pre-release position for ON_START auto-resume",
        )
        assertEquals(
            null,
            controller.capturedPositionForPlan(nextPlanSameRemoteId),
            "Different clientSessionId sharing the same remote PlaySessionId must remain isolated",
        )
        assertEquals(listOf("srv-a:u1", "srv-a:u1"), events.map { it.serverId })
        assertEquals(listOf("frama-sess-1", "frama-sess-1"), events.map { it.clientSessionId })
    }

    @Test
    fun finishSessionRevokesRelayOnlyOnReleaseOrSourceSwitchWithoutBreakingEndedReplay() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val revoked = mutableListOf<String>()
        val repo = FakeRecordingRepository(events, revoked)
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(repo, engine, this)

        val ep1 = PlaybackPlan(
            itemId = "ep-1",
            title = "Episode 1",
            streamUrl = "https://emby.example/ep1",
            relayStreamUrl = "http://127.0.0.1:45001/r/0123456789abcdef0123456789abcdef",
            playSessionId = "ps-1",
            mediaSourceId = "src-1",
            serverId = "srv-a",
            clientSessionId = "cid-ep1",
        )
        val ep2 = ep1.copy(
            itemId = "ep-2",
            title = "Episode 2",
            playSessionId = "ps-2",
            clientSessionId = "cid-ep2",
        )

        controller.startSession(ep1, startPositionMs = 0L)
        engine.simulatedPositionMs = 60_000L

        // Reaching ENDED calls finishSession(releaseEngine = false): must NOT revoke relay yet so user can replay/rewind.
        controller.finishSession(releaseEngine = false)
        controller.awaitFinalization()
        assertEquals(emptyList(), revoked)

        // Switching to Episode 2 loads ep2 first and revokes ep1's loopback relay grant cleanly.
        controller.startSession(ep2, startPositionMs = 0L)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("cid-ep1"), revoked)

        // Exiting playback (releaseEngine = true) revokes ep2 idempotently (even if finishSession is called twice).
        controller.finishSession(releaseEngine = true)
        controller.finishSession(releaseEngine = true)
        controller.awaitFinalization()
        assertEquals(listOf("cid-ep1", "cid-ep2"), revoked)
    }

    @Test
    fun discardedOrCancelledResolutionRevokesOrphanRelayAndAutoPlayFalsePreservesPause() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val revoked = mutableListOf<String>()
        val orphanPlan = PlaybackPlan(
            itemId = "ep-orphan",
            title = "Orphan",
            streamUrl = "https://emby.example/orphan",
            playSessionId = "ps-orphan",
            mediaSourceId = "src-1",
            serverId = "srv-a",
            clientSessionId = "cid-orphan-cancel",
            relayStreamUrl = "http://127.0.0.1:45001/r/0123456789abcdef0123456789abcdef",
        )
        val repo = FakeRecordingRepository(
            events = events,
            revokedSessions = revoked,
            delayedPlanToResolve = orphanPlan,
            resolveDelayMs = 100L,
        )
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(repo, engine, this)

        // 1. Cancel caller coroutine while resolvePlayback is in-flight -> orphan plan's relay must be revoked!
        val uiJob = launch {
            controller.resolvePlaybackManaged("ep-orphan", null)
        }
        testScheduler.advanceTimeBy(20L)
        uiJob.cancel()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("cid-orphan-cancel"), revoked)

        // 2. Discarded resolved plan revokes its relay handle directly.
        controller.revokeDiscardedPlan(orphanPlan.copy(clientSessionId = "cid-discarded-late"))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("cid-orphan-cancel", "cid-discarded-late"), revoked)

        // 3. Reloading while paused (`autoPlay = false`) passes autoPlay=false to engine and reports START with isPaused=true.
        controller.startSession(orphanPlan.copy(clientSessionId = "cid-paused"), startPositionMs = 42_000L, autoPlay = false)
        testScheduler.advanceUntilIdle()
        assertEquals(false, engine.lastAutoPlay)
        assertEquals(true, events.last().isPaused)
    }

    @Test
    fun resolvePlaybackManagedWithMaxBitrateForwardsLimitAndRevokesOnCancellation() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val revoked = mutableListOf<String>()
        val recordedBitrates = mutableListOf<Long?>()
        val cellularPlan = PlaybackPlan(
            itemId = "m-5g",
            title = "5G Limited",
            streamUrl = "https://emby.example/5g",
            playSessionId = "ps-5g",
            mediaSourceId = "src-5g",
            serverId = "srv-a",
            clientSessionId = "cid-5g-cancel",
            relayStreamUrl = "http://127.0.0.1:45001/r/0123456789abcdef0123456789abcdef",
        )
        val repo = FakeRecordingRepository(
            events = events,
            revokedSessions = revoked,
            delayedPlanToResolve = cellularPlan,
            resolveDelayMs = 100L,
            recordedBitrates = recordedBitrates,
        )
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(repo, engine, this)

        val job = launch {
            controller.resolvePlaybackManaged("m-5g", null, maxBitrateBps = 8_000_000L)
        }
        testScheduler.advanceTimeBy(25L)
        job.cancel()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf<Long?>(8_000_000L), recordedBitrates)
        assertEquals(listOf("cid-5g-cancel"), revoked)
    }

    @Test
    fun abandonSessionAfterManualPlayedSuppressesStoppedAndRevokesRelayOnRelease() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val revoked = mutableListOf<String>()
        val plan = PlaybackPlan(
            itemId = "m-watched",
            title = "Watched Movie",
            streamUrl = "https://emby.example/watched",
            playSessionId = "ps-watched",
            mediaSourceId = "src-1",
            serverId = "srv-a",
            clientSessionId = "cid-watched-1",
            relayStreamUrl = "http://127.0.0.1:45001/r/0123456789abcdef0123456789abcdef",
        )
        val repo = FakeRecordingRepository(events = events, revokedSessions = revoked)
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(repo, engine, this)

        controller.startSession(plan, startPositionMs = 0L)
        engine.simulatedPositionMs = 900_000L
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(PlaybackEventKind.START), events.map { it.kind })

        // User marks the active item as watched: abandon session without emitting STOPPED(900s).
        controller.abandonSessionAfterManualPlayed(releaseEngine = false)
        assertTrue(controller.isSessionTerminated())
        controller.reportPeriodicProgress(isPaused = false)
        controller.reportPaused(isPaused = true)
        controller.finishSession(releaseEngine = false)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(PlaybackEventKind.START), events.map { it.kind })
        assertEquals(emptyList(), revoked)

        // Exiting the player still releases the engine & revokes loopback relay WITHOUT sending STOPPED.
        controller.finishSession(releaseEngine = true)
        controller.awaitFinalization()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(PlaybackEventKind.START), events.map { it.kind })
        assertEquals(listOf("cid-watched-1"), revoked)

        // Direct abandon with releaseEngine = true immediately revokes relay without STOPPED.
        val plan2 = plan.copy(playSessionId = "ps-watched-2", clientSessionId = "cid-watched-2")
        controller.startSession(plan2, startPositionMs = 0L)
        testScheduler.advanceUntilIdle()
        controller.abandonSessionAfterManualPlayed(releaseEngine = true)
        controller.awaitFinalization()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(PlaybackEventKind.START, PlaybackEventKind.START), events.map { it.kind })
        assertEquals(listOf("cid-watched-1", "cid-watched-2"), revoked)
    }

    private class DelayedStartRecordingRepository(
        private val completedOrder: MutableList<PlaybackEventKind>,
    ) : EmbyRepository {
        override fun coreVersion(): String = "0.1.0"
        override suspend fun verifyServer(
            serverUrl: String,
            serverKind: ServerKind,
            proxyUrl: String?,
        ): ServerPublicInfo = error("unused")
        override suspend fun listServers(): List<ServerProfile> = emptyList()
        override suspend fun getActiveServerAuthContext(): ServerAuthContext = error("unused")
        override suspend fun addAndLoginServer(request: ServerLoginRequest): ServerProfile = error("unused")
        override suspend fun switchActiveServer(serverId: String) = Unit
        override suspend fun removeServer(serverId: String) = Unit
        override suspend fun getLibraryViews(): List<MediaLibraryView> = emptyList()
        override suspend fun getHomeData(): HomeData = error("unused")
        override suspend fun getLibraryItems(query: LibraryQuery): PagedItems = error("unused")
        override suspend fun getItemDetail(itemId: String): ItemDetail = error("unused")
        override suspend fun getSeasons(seriesId: String): List<SeasonInfo> = emptyList()
        override suspend fun getEpisodes(seriesId: String, seasonId: String): List<EpisodeItem> = emptyList()
        override suspend fun searchItems(keyword: String, limit: Int, includeItemTypes: String?): List<MediaCard> = emptyList()
        override suspend fun getAppPreferences(): AppPreferences = AppPreferences()
        override suspend fun saveAppPreferences(preferences: AppPreferences): AppPreferences = preferences
        override suspend fun getOfflineQueueCount(): Int = 0
        override suspend fun getEpisodePlaybackContext(itemId: String): EpisodePlaybackContext = EpisodePlaybackContext()
        override suspend fun setItemPlayed(itemId: String, played: Boolean) = Unit
        override suspend fun setItemFavorite(itemId: String, favorite: Boolean) = Unit
        override suspend fun getPersonItems(personId: String, personName: String?, limit: Int): List<MediaCard> = emptyList()
        override suspend fun listServerEndpoints(serverId: String): List<ServerEndpoint> = emptyList()
        override suspend fun addServerEndpoint(serverId: String, label: String, rawUrl: String): List<ServerEndpoint> = emptyList()
        override suspend fun removeServerEndpoint(serverId: String, endpointId: Long): List<ServerEndpoint> = emptyList()
        override suspend fun probeServerEndpoints(serverId: String): List<EndpointProbeResult> = emptyList()
        override suspend fun selectServerEndpoint(serverId: String, rawUrl: String): ServerProfile = error("unused")
        override suspend fun checkAppUpdate(
            currentVersion: String,
            preferredAbi: String,
            customSourceUrl: String?,
        ): AppUpdateInfo = AppUpdateInfo(currentVersion, currentVersion, false, "")
        override suspend fun resolvePlayback(itemId: String, mediaSourceId: String?): PlaybackPlan = error("unused")
        override suspend fun reportPlaybackEvent(event: PlaybackEventInput): PlaybackReportResult {
            if (event.kind == PlaybackEventKind.START) {
                kotlinx.coroutines.delay(100L)
            }
            completedOrder += event.kind
            return PlaybackReportResult.SENT
        }
        override suspend fun flushOfflinePlaybackEvents(): FlushOfflineResult = FlushOfflineResult(0, 0, 0, false)
        override suspend fun startLanPairing(lanIp: String): PairingSession = error("unused")
        override suspend fun pollLanPairingResult(token: String): ServerLoginRequest? = null
        override suspend fun stopLanPairing() = Unit
    }

    private class FakePlayerEngine : PlayerEngine {
        override val state: StateFlow<PlayerUiState> = MutableStateFlow(PlayerUiState())
        override val progress: StateFlow<PlayerProgressState> = MutableStateFlow(PlayerProgressState())
        override val tracks: StateFlow<TrackCatalog> = MutableStateFlow(TrackCatalog())
        var simulatedPositionMs: Long = 0L
        var releaseCount: Int = 0
        var lastAutoPlay: Boolean = true

        override fun currentPositionMs(): Long = simulatedPositionMs
        override fun load(plan: PlaybackPlan, startPositionMs: Long, autoPlay: Boolean) {
            simulatedPositionMs = startPositionMs
            lastAutoPlay = autoPlay
        }
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) {
            simulatedPositionMs = positionMs
        }
        override fun setSpeed(speed: Float) = Unit
        override fun selectAudioTrack(trackId: String) = Unit
        override fun selectSubtitleTrack(trackId: String?) = Unit
        override fun setBufferPreset(preset: BufferPreset) = Unit
        override fun applySubtitleAppearance(appearance: SubtitleAppearance) = Unit
        override fun release() {
            releaseCount += 1
            // Real ExoPlayer returns 0 after release(); controller must have captured position beforehand.
            simulatedPositionMs = 0L
        }
    }

    @Test
    fun recordPlaybackFailureManagedAutoRetriesSingleCallDeduplicatesAndAwaitsOnShutdown() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val recordedFailures = mutableListOf<PlaybackFailureSampleInput>()
        val repo = FakeRecordingRepository(
            events = events,
            recordedFailures = recordedFailures,
            failNextDiagnosticsCount = 1,
        )
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(
            repository = repo,
            engine = engine,
            appScope = this,
            diagnosticRetryDelaysMs = listOf(0L, 0L),
        )
        val sample = PlaybackFailureSampleInput(
            category = PlaybackFailureCategory.DECODER_UNSUPPORTED,
            errorCode = "ERROR_CODE_DECODING_FAILED",
            videoCodec = "video/hevc",
            deviceAbi = "armeabi-v7a",
            memoryTier = "low_32bit",
            androidSdk = 29,
            usedLocalRelay = true,
            assLibassEnabled = true,
            autoFrameRateEnabled = false,
        )

        // Single production call: first attempt fails transiently -> controller auto-retries and succeeds (P2-E).
        controller.recordPlaybackFailureManaged(reportId = 42L, input = sample)
        controller.awaitPendingDiagnostics(timeoutMs = 2_000L)
        assertEquals(1, recordedFailures.size)

        // Duplicate call for already-recorded reportId is ignored cleanly.
        controller.recordPlaybackFailureManaged(reportId = 42L, input = sample).join()
        assertEquals(1, recordedFailures.size)

        // Exhausting all 3 attempts clears inFlight so a later retry remains possible.
        val alwaysFailRepo = FakeRecordingRepository(
            events = events,
            recordedFailures = recordedFailures,
            failNextDiagnosticsCount = 3,
        )
        val ctrl2 = PlaybackSessionController(
            repository = alwaysFailRepo,
            engine = engine,
            appScope = this,
            diagnosticRetryDelaysMs = listOf(0L, 0L),
        )
        ctrl2.recordPlaybackFailureManaged(reportId = 77L, input = sample).join()
        assertEquals(1, recordedFailures.size)
        // Next call after transient outage resolves succeeds!
        ctrl2.recordPlaybackFailureManaged(reportId = 77L, input = sample).join()
        assertEquals(2, recordedFailures.size)
    }

    @Test
    fun reloadActivePlanPreservesCloudSessionWithoutPrematureStopped() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val repo = FakeRecordingRepository(events = events, recordedFailures = mutableListOf())
        val engine = FakePlayerEngine()
        val controller = PlaybackSessionController(
            repository = repo,
            engine = engine,
            appScope = this,
        )
        val initialPlan = PlaybackPlan(
            itemId = "movie-1",
            title = "Orbital Horizon",
            streamUrl = "https://media.example/stream.mkv",
            playSessionId = "ps-1",
            mediaSourceId = "src-1",
            clientSessionId = "cid-live-1",
        )
        controller.startSession(initialPlan, startPositionMs = 0L, autoPlay = true)
        runCurrent()
        assertEquals(listOf(PlaybackEventKind.START), events.map { it.kind })

        val updatedPlan = initialPlan.copy(
            externalSubtitles = listOf(
                ExternalSubtitle(
                    id = "local-1",
                    label = "本地特效字幕.ass",
                    language = "zho",
                    format = "ASS",
                    mimeType = "text/x-ssa",
                    url = "file:///data/local_subtitles/sub1.ass",
                ),
            ),
        )
        assertTrue(controller.reloadActivePlan(updatedPlan, startPositionMs = 120_000L, autoPlay = true))
        runCurrent()
        // Hot-reloading local subtitles MUST NOT emit STOPPED or duplicate START on the same session!
        assertEquals(listOf(PlaybackEventKind.START), events.map { it.kind })
        assertFalse(controller.isSessionTerminated())

        // Subsequent periodic progress & final stop continue reporting normally on cid-live-1.
        engine.simulatedPositionMs = 150_000L
        controller.reportPeriodicProgress(isPaused = false)
        runCurrent()
        engine.simulatedPositionMs = 300_000L
        controller.finishSession(releaseEngine = false)
        runCurrent()
        assertEquals(
            listOf(PlaybackEventKind.START, PlaybackEventKind.PROGRESS, PlaybackEventKind.STOPPED),
            events.map { it.kind },
        )
        // Once terminated, reloadActivePlan returns false so callers know to resolve a fresh session.
        assertFalse(controller.reloadActivePlan(updatedPlan, startPositionMs = 300_000L, autoPlay = true))
    }

    @Test
    fun shutdownDiagnosticsCancelsDefaultBackoffRetriesBeforeRepositoryClose() = runTest {
        val events = mutableListOf<PlaybackEventInput>()
        val recordedFailures = mutableListOf<PlaybackFailureSampleInput>()
        var attemptsCount = 0
        var repositoryClosed = false
        var callsAfterClose = 0
        val repo = FakeRecordingRepository(
            events = events,
            recordedFailures = recordedFailures,
            failNextDiagnosticsCount = 10,
            onDiagnosticAttempt = {
                attemptsCount += 1
                if (repositoryClosed) {
                    callsAfterClose += 1
                }
            },
        )
        val engine = FakePlayerEngine()
        // Production default backoff (250ms + 750ms) with immediate Activity teardown (P2-02).
        val controller = PlaybackSessionController(
            repository = repo,
            engine = engine,
            appScope = this,
        )
        val sample = PlaybackFailureSampleInput(
            category = PlaybackFailureCategory.NETWORK_HTTP,
            errorCode = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            deviceAbi = "arm64-v8a",
            memoryTier = "standard",
            androidSdk = 30,
            usedLocalRelay = true,
            assLibassEnabled = true,
            autoFrameRateEnabled = false,
        )

        controller.recordPlaybackFailureManaged(reportId = 99L, input = sample)
        // Drive virtual clock through attempt #1 (t=0) and attempt #2 (t=250ms) so the job is
        // actively suspended inside the default 750ms backoff when Activity teardown begins (P2-02).
        runCurrent()
        assertEquals(1, attemptsCount)
        advanceTimeBy(250L)
        runCurrent()
        assertEquals(2, attemptsCount)

        // Shutdown budget (500ms) expires before the 750ms backoff finishes -> MUST cancel & join
        // the pending retry strictly before repository.close()!
        controller.shutdownDiagnostics(timeoutMs = 500L)
        repositoryClosed = true

        // Submitting new samples after shutdown MUST be ignored, and advancing 10s yields ZERO post-close calls.
        controller.recordPlaybackFailureManaged(reportId = 100L, input = sample)
        advanceTimeBy(10_000L)
        advanceUntilIdle()

        assertEquals(2, attemptsCount, "3rd retry must be cancelled during shutdown before repository close")
        assertEquals(0, callsAfterClose, "No diagnostic repository call may execute after repository close")
    }

    private class FakeRecordingRepository(
        private val events: MutableList<PlaybackEventInput>,
        private val revokedSessions: MutableList<String> = mutableListOf(),
        private val delayedPlanToResolve: PlaybackPlan? = null,
        private val resolveDelayMs: Long = 0L,
        private val recordedFailures: MutableList<PlaybackFailureSampleInput> = mutableListOf(),
        private var failNextDiagnosticsCount: Int = 0,
        private val onDiagnosticAttempt: (() -> Unit)? = null,
        private val recordedBitrates: MutableList<Long?> = mutableListOf(),
    ) : EmbyRepository {
        override fun coreVersion(): String = "0.1.0"
        override suspend fun verifyServer(
            serverUrl: String,
            serverKind: ServerKind,
            proxyUrl: String?,
        ): ServerPublicInfo = error("unused")
        override suspend fun listServers(): List<ServerProfile> = emptyList()
        override suspend fun getActiveServerAuthContext(): ServerAuthContext = error("unused")
        override suspend fun addAndLoginServer(request: ServerLoginRequest): ServerProfile = error("unused")
        override suspend fun switchActiveServer(serverId: String) = Unit
        override suspend fun removeServer(serverId: String) = Unit
        override suspend fun getLibraryViews(): List<MediaLibraryView> = emptyList()
        override suspend fun getHomeData(): HomeData = error("unused")
        override suspend fun getLibraryItems(query: LibraryQuery): PagedItems = error("unused")
        override suspend fun getItemDetail(itemId: String): ItemDetail = error("unused")
        override suspend fun getSeasons(seriesId: String): List<SeasonInfo> = emptyList()
        override suspend fun getEpisodes(seriesId: String, seasonId: String): List<EpisodeItem> = emptyList()
        override suspend fun searchItems(keyword: String, limit: Int, includeItemTypes: String?): List<MediaCard> = emptyList()
        override suspend fun getAppPreferences(): AppPreferences = AppPreferences()
        override suspend fun saveAppPreferences(preferences: AppPreferences): AppPreferences = preferences
        override suspend fun getOfflineQueueCount(): Int = 0
        override suspend fun getEpisodePlaybackContext(itemId: String): EpisodePlaybackContext = EpisodePlaybackContext()
        override suspend fun setItemPlayed(itemId: String, played: Boolean) = Unit
        override suspend fun setItemFavorite(itemId: String, favorite: Boolean) = Unit
        override suspend fun getPersonItems(personId: String, personName: String?, limit: Int): List<MediaCard> = emptyList()
        override suspend fun listServerEndpoints(serverId: String): List<ServerEndpoint> = emptyList()
        override suspend fun addServerEndpoint(serverId: String, label: String, rawUrl: String): List<ServerEndpoint> = emptyList()
        override suspend fun removeServerEndpoint(serverId: String, endpointId: Long): List<ServerEndpoint> = emptyList()
        override suspend fun probeServerEndpoints(serverId: String): List<EndpointProbeResult> = emptyList()
        override suspend fun selectServerEndpoint(serverId: String, rawUrl: String): ServerProfile = error("unused")
        override suspend fun checkAppUpdate(
            currentVersion: String,
            preferredAbi: String,
            customSourceUrl: String?,
        ): AppUpdateInfo = AppUpdateInfo(currentVersion, currentVersion, false, "")
        override suspend fun resolvePlayback(itemId: String, mediaSourceId: String?): PlaybackPlan {
            recordedBitrates += null
            if (resolveDelayMs > 0L) {
                kotlinx.coroutines.delay(resolveDelayMs)
            }
            return delayedPlanToResolve ?: error("unused")
        }
        override suspend fun resolvePlaybackWithOptions(
            itemId: String,
            mediaSourceId: String?,
            maxBitrateBps: Long?,
        ): PlaybackPlan {
            recordedBitrates += maxBitrateBps
            if (resolveDelayMs > 0L) {
                kotlinx.coroutines.delay(resolveDelayMs)
            }
            return delayedPlanToResolve ?: error("unused")
        }
        override suspend fun revokePlaybackRelay(clientSessionId: String) {
            revokedSessions += clientSessionId
        }
        override suspend fun reportPlaybackEvent(event: PlaybackEventInput): PlaybackReportResult {
            events += event
            return PlaybackReportResult.SENT
        }
        override suspend fun flushOfflinePlaybackEvents(): FlushOfflineResult = FlushOfflineResult(0, 0, 0, false)
        override suspend fun startLanPairing(lanIp: String): PairingSession = error("unused")
        override suspend fun pollLanPairingResult(token: String): ServerLoginRequest? = null
        override suspend fun stopLanPairing() = Unit
        override suspend fun recordPlaybackFailureSample(
            input: PlaybackFailureSampleInput,
        ): PlaybackDiagnosticsSummary {
            onDiagnosticAttempt?.invoke()
            if (failNextDiagnosticsCount > 0) {
                failNextDiagnosticsCount -= 1
                error("transient storage failure")
            }
            recordedFailures += input
            return PlaybackDiagnosticsSummary(totalSamples = recordedFailures.size)
        }
    }
}
